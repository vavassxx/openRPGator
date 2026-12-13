package rpg.engine.client;

import rpg.engine.render.desktop.LwjglRenderer;
import rpg.engine.runtime.GameRuntime;
import rpg.engine.script.client.ClientScriptEngine;
import rpg.engine.network.*;
import rpg.engine.core.component.Transform;
import rpg.engine.core.io.DataDir;
import rpg.engine.pak.PakAssets;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Desktop game client — connects to a server, renders the ground map streamed by the host
 * (`MapPacket`), receives snapshots for entity state, and sends keyboard input.
 *
 * Features: main menu, in-game HUD, toast notifications, modal choice dialogs, host-driven
 * widget overlays (with buttons) and a client-side Lua "mini-sandbox" for scripted screens.
 *
 * Usage:
 *   openRPGator [options] [map.rmap]
 *     --local-server [port]       Start in-process local server (default port 27991)
 *     --connect host:port         Connect to server
 *     --name player               Player name (default: "player")
 *     --zoom factor               Initial tile zoom (default: auto-fit)
 */
public final class DesktopClientMain implements DesktopClientSession.Listener {

    private static final int DEFAULT_PORT = 27991;
    private static final String DEFAULT_HOST = "127.0.0.1";
    private static final String DEFAULT_NAME = "player";
    private static final int DEFAULT_TICK_HZ = 20;
    private static final long TOAST_DURATION_MS = 4000;

    private static final Path CONFIG_DIR = Path.of(System.getProperty("user.home"), ".openrpgator");
    private static final Path CONFIG_FILE = CONFIG_DIR.resolve("client.properties");

    enum Screen { MENU, SETTINGS, CONTROLS, LOADING, GAME }
    private volatile Screen screen = Screen.MENU;

    /** Rebinds the same handful of GLFW keys — the ONLY hard-coded game actions. */
    enum Action {
        MOVE_UP("Move up", LwjglRenderer.KEY_W),
        MOVE_DOWN("Move down", LwjglRenderer.KEY_S),
        MOVE_LEFT("Move left", LwjglRenderer.KEY_A),
        MOVE_RIGHT("Move right", LwjglRenderer.KEY_D),
        PRIMARY("Primary", LwjglRenderer.KEY_J),
        SECONDARY("Secondary", LwjglRenderer.KEY_K),
        INTERACT("Interact", LwjglRenderer.KEY_L),
        INVENTORY("Inventory", LwjglRenderer.KEY_I),
        CAMERA_FOLLOW("Camera follow", LwjglRenderer.KEY_C);
        final String label;
        final int dflt;
        Action(String label, int dflt) { this.label = label; this.dflt = dflt; }
    }
    private final Map<Action, Integer> binds = new EnumMap<>(Action.class);
    { for (Action a : Action.values()) binds.put(a, a.dflt); } // defaults, overridden by config
    private int rebindRow = -1; // Action.values() index while waiting for a key press

    private void resetControls() {
        for (Action a : Action.values()) binds.put(a, a.dflt);
        rebindRow = -1;
        addToast("Controls reset to defaults");
        saveConfig();
    }
    private int bind(Action a) { return binds.getOrDefault(a, 0); }

    private static final int FIELD_CAPACITY = 512;

    private static final Path PAK_CACHE_DIR = CONFIG_DIR.resolve("paks");

    private final LwjglRenderer renderer;
    private final DesktopClientSession session;

    private final List<Path> loadedPaks = new ArrayList<>();
    private volatile long pakReceived, pakTotal;
    private volatile boolean pakDownloading;
    private volatile String pakStatus = "";
    private volatile PakAssets pakAssets = PakAssets.empty();
    /** Set by the network thread when new assets landed; consumed by the render thread for GL upload. */
    private final AtomicBoolean applyAssetsPending = new AtomicBoolean(false);

    private GameRuntime runtime;
    /** Ground map streamed by the server ({@link MapPacket}); null → empty floor (no connection). */
    private volatile MapPacket netMap;
    private Path mapPath;
    private DesktopLocalServer localServer;
    private int localPort = DEFAULT_PORT;
    private int localTickRate = DEFAULT_TICK_HZ;
    private String connectHost = DEFAULT_HOST;
    private int connectPort = DEFAULT_PORT;
    private String playerName = DEFAULT_NAME;
    private Double zoomArg = null;
    /** True once an explicit CLI or server zoom is in force; disables auto-fit. */
    private boolean zoomLocked;
    /** Map whose server-provided zoom still has to be applied on the render thread. */
    private volatile MapPacket pendingZoom;

    private SettingsField nameField;
    private SettingsField tickRateField;
    private int focusedField; // index into settingsFields when on SETTINGS

    private final AtomicReference<Snapshot> latestSnapshot = new AtomicReference<>(new Snapshot(List.of()));
    private final AtomicLong localPlayerId = new AtomicLong(-1);
    private volatile String statusText = "Offline";
    private volatile boolean connected;
    /** When enabled, the camera continuously follows the local player. */
    private boolean cameraFollow = true;
    private final Map<Long, SmoothPosition> smoothPositions = new HashMap<>();
    private record SmoothPosition(double x, double y, double elevation, long updatedAt) {}

    private final List<ToastRecord> toasts = new CopyOnWriteArrayList<>();
    private volatile ActiveDialog activeDialog;
    /** Host-driven widget overlay (UiLayout kind "layout"); rendered blindly. */
    private volatile List<UiWidget> hudWidgets = List.of();
    private volatile List<String> hudStrings = List.of();

    /**
     * Client-side "mini-sandbox": server-pushed Lua scripts drive custom HUD screens (inventory…)
     * and forward host-chosen command values back to the server. Optional — without a script the
     * widget overlay renders the server layout as-is.
     */
    private final ClientScriptEngine clientScript;

    private record ToastRecord(String text, long timestamp) {}
    private record ActiveDialog(long dialogId, String text, List<String> choices) {}

    public static void main(String[] args) throws Exception {
        new DesktopClientMain(args);
    }

    private DesktopClientMain(String[] args) throws Exception {
        // ── Parse arguments ──────────────────────────────────────
        parseArgs(args);
        zoomLocked = zoomArg != null;
        loadConfig();

        // The server host folder (~/.openrpgator/data/host) is created up-front, so starting the
        // local server or dropping maps/packs in later always finds the folder (legacy data/maps,
        // data/paks are migrated in too). ServerConfig.resolve also creates it, as a safety net.
        try {
            DataDir.ensure();
        } catch (IOException e) {
            System.err.println("openRPGator: cannot create data folder " + DataDir.root() + ": " + e.getMessage());
        }

        // ── Renderer ─────────────────────────────────────────────
        renderer = new LwjglRenderer(1280, 720, "openRPGator");
        session = new DesktopClientSession(this);
        clientScript = new ClientScriptEngine(new ClientScriptEngine.Sink() {
            @Override public void sendCommand(int code, String arg) { session.cmd(code, arg); }
            @Override public void notify(String text) { addToast(text); }
            @Override public void layout(List<Map<String, Object>> widgets, List<String> strings) { /* render loop reads accessors */ }
        });

        if (zoomArg != null) renderer.setZoom(zoomArg);

        // ── Main loop ────────────────────────────────────────────
        while (!renderer.shouldClose()) {
            renderer.poll();

            // Upload client assets on the render thread (the GL context lives here). onConnected
            // builds PakAssets on the network thread and only sets the flag.
            if (applyAssetsPending.getAndSet(false)) {
                renderer.setTileImages(pakAssets.tileImages());
                renderer.setSpriteImages(pakAssets.spriteImages(), pakAssets.spriteKeys());
            }

            int w = renderer.windowWidth(), h = renderer.windowHeight();
            if (w <= 0 || h <= 0 || renderer.framebufferWidth() <= 0 || renderer.framebufferHeight() <= 0) {
                // Minimized on Windows reports a 0x0 window/framebuffer; wait for events until restored.
                renderer.waitEventsTimeout(0.05);
                continue;
            }

            switch (screen) {
                case MENU -> renderMenu(w, h);
                case SETTINGS -> renderSettings(w, h);
                case CONTROLS -> renderControls(w, h);
                case LOADING -> renderLoading(w, h);
                case GAME -> renderGame(w, h);
            }

            if (!renderer.isClosed()) renderer.end();
        }

        // ── Cleanup ──────────────────────────────────────────────
        if (localServer != null) localServer.stop();
        session.disconnect();
        renderer.close();
        saveConfig();
    }

    // ── Argument parsing ──────────────────────────────────────────
    private void parseArgs(String[] args) {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--local-server" -> {
                    localPort = DEFAULT_PORT;
                    if (i + 1 < args.length && !args[i + 1].startsWith("--"))
                        try { localPort = Integer.parseInt(args[++i]); } catch (NumberFormatException ignored) {}
                }
                case "--connect" -> { if (i + 1 < args.length) { connectTo(args[++i]); } }
                case "--name" -> { if (i + 1 < args.length) playerName = args[++i]; }
                case "--zoom" -> {
                    if (i + 1 < args.length)
                        try { zoomArg = Double.parseDouble(args[++i]); } catch (NumberFormatException ignored) {}
                }
                case "--local-tick-rate" -> {
                    if (i + 1 < args.length)
                        try { localTickRate = Integer.parseInt(args[++i]); } catch (NumberFormatException ignored) {}
                }
            }
        }
    }

    private void connectTo(String target) {
        String[] parts = target.contains(":") ? target.split(":", 2) : new String[]{target, String.valueOf(DEFAULT_PORT)};
        connectHost = parts[0].isEmpty() ? DEFAULT_HOST : parts[0];
        try { connectPort = Integer.parseInt(parts[1]); } catch (NumberFormatException e) { connectPort = DEFAULT_PORT; }
    }

    private void loadConfig() {
        Properties cfg = new Properties();
        if (Files.exists(CONFIG_FILE)) {
            try {
                try (InputStream in = Files.newInputStream(CONFIG_FILE)) { cfg.load(in); }
            } catch (IOException ignored) {}
        }
        playerName = cfg.getProperty("name", playerName);
        String savedTick = cfg.getProperty("localTick");
        try { if (savedTick != null) localTickRate = Integer.parseInt(savedTick); } catch (NumberFormatException ignored) {}
        String savedConnect = cfg.getProperty("connect");
        if (savedConnect != null && connectHost.equals(DEFAULT_HOST)) connectTo(savedConnect);
        for (Action a : Action.values()) {
            String saved = cfg.getProperty("bind." + a.name());
            if (saved != null) {
                try { binds.put(a, Integer.parseInt(saved)); } catch (NumberFormatException ignored) {}
            }
        }
    }

    private void saveConfig() {
        try {
            Files.createDirectories(CONFIG_FILE.getParent());
            Properties cfg = new Properties();
            cfg.setProperty("name", playerName);
            cfg.setProperty("localTick", String.valueOf(localTickRate));
            cfg.setProperty("connect", connectHost + ":" + connectPort);
            for (Action a : Action.values()) cfg.setProperty("bind." + a.name(), String.valueOf(bind(a)));
            try (OutputStream out = Files.newOutputStream(CONFIG_FILE)) { cfg.store(out, "openRPGator client config"); }
        } catch (IOException ignored) {}
    }

    // ══════════════════════════════════════════════════════════════
    //  MENU SCREEN
    // ══════════════════════════════════════════════════════════════
    private void renderMenu(int w, int h) {
        renderer.begin(w, h);

        double cx = w / 2.0, cy = h / 2.0;

        String appTitle = "openRPGator";
        renderer.uiTextBold(null, cx - renderer.uiTextWidth(null, appTitle, 34f, true) / 2, cy - 160, appTitle, 34f, 0.94f, 0.84f, 0.36f);
        String subtitle = "Desktop Client";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, subtitle, 14.5f) / 2, cy - 110, subtitle, 14.5f, 0.68f, 0.71f, 0.78f);

        String nameLine = "Name: " + playerName;
        renderer.uiText(null, cx - renderer.uiTextWidth(null, nameLine, 13.5f) / 2, cy - 82, nameLine, 13.5f, 0.58f, 0.61f, 0.68f);

        double bw = 300, bh = 40, gap = 50, startY = cy - 36;

        boolean serverRunning = localServer != null && localServer.isRunning();
        if (serverRunning) {
            if (button(cx - bw / 2, startY, bw, bh, "Stop Local Server (port " + localPort + ")"))
                stopLocalServer();
        } else {
            if (button(cx - bw / 2, startY, bw, bh, "Local Server (port " + localPort + ")"))
                startLocalServer();
        }
        if (button(cx - bw / 2, startY + gap, bw, bh, "Connect to " + connectHost + ":" + connectPort))
            connectRemote();
        if (button(cx - bw / 2, startY + gap * 2, bw, bh, "Settings"))
            openSettings();
        if (button(cx - bw / 2, startY + gap * 3, bw, bh, "Controls"))
            { rebindRow = -1; screen = Screen.CONTROLS; }
        if (button(cx - bw / 2, startY + gap * 4, bw, bh, "Quit"))
            renderer.close();

        renderFooterStatus(h);
        renderToasts(w, h);
    }

    private void openSettings() {
        if (nameField == null) {
            nameField = new SettingsField("Player name", playerName);
            tickRateField = new SettingsField("Local server tick rate (Hz)", String.valueOf(localTickRate));
        }
        focusedField = 0;
        screen = Screen.SETTINGS;
    }

    private void startLocalServer() {
        try {
            if (localServer == null) localServer = new DesktopLocalServer();
            localServer.setHostDir(DataDir.host());
            localServer.setTickRate(localTickRate);
            localServer.start(localPort);
            int regions = localServer.regionCount();
            mapPath = localServer.autoMapPath();
            if (regions > 0) addToast("Host regions: " + regions);
            else if (mapPath != null) addToast("Host map: " + mapPath.getFileName());
            statusText = "Local server on " + localPort + " @ " + localTickRate + " Hz - connecting...";
            beginConnect("127.0.0.1", localPort, playerName);
        } catch (Exception e) {
            statusText = "Failed: " + e.getMessage();
            addToast("Local server error: " + e.getMessage());
        }
    }

    private void stopLocalServer() {
        if (localServer != null) localServer.stop();
        connected = false;
        session.disconnect();
        localPlayerId.set(-1);
        activeDialog = null;
        hudWidgets = List.of();
        hudStrings = List.of();
        renderer.clearServerUiFonts();
        statusText = "Local server stopped";
        screen = Screen.MENU;
        addToast("Local server stopped");
    }

    private void connectRemote() {
        statusText = "Connecting to " + connectHost + ":" + connectPort + "...";
        beginConnect(connectHost, connectPort, playerName);
    }

    private void beginConnect(String host, int port, String name) {
        synchronized (loadedPaks) { loadedPaks.clear(); }
        pakReceived = 0;
        pakTotal = 0;
        pakDownloading = false;
        pakStatus = "Connecting...";
        connected = false;
        activeDialog = null;
        hudWidgets = List.of();
        hudStrings = List.of();
        renderer.clearServerUiFonts();
        screen = Screen.LOADING;
        session.connect(host, port, name);
    }

    // ══════════════════════════════════════════════════════════════
    //  SETTINGS SCREEN
    // ══════════════════════════════════════════════════════════════
    private void renderSettings(int w, int h) {
        renderer.begin(w, h);

        double cx = w / 2.0;
        double top = 68;
        renderer.uiTextBold(null, cx - renderer.uiTextWidth(null, "Settings", 30f, true) / 2, top, "Settings", 30f, 0.94f, 0.84f, 0.36f);
        String subtitle = "Local server uses the data/host folder automatically";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, subtitle, 14f) / 2,
                top + 46, subtitle, 14f, 0.68f, 0.71f, 0.78f);

        SettingsField[] fields = { nameField, tickRateField };
        double fw = 560, fh = 42, fX = cx - fw / 2, fY = top + 100;
        double gap = 74;
        double valH = renderer.uiTextHeight(null, 15f);

        for (int i = 0; i < fields.length; i++) {
            SettingsField f = fields[i];
            double y = fY + i * gap;
            boolean focused = i == focusedField;
            renderer.uiText(null, fX, y - 22, f.label(), 13f, 0.68f, 0.7f, 0.76f);
            if (focused)
                renderer.rect(fX, y, fw, fh, 0.2f, 0.35f, 0.25f, 0.95f);
            else
                renderer.rect(fX, y, fw, fh, 0.1f, 0.12f, 0.16f, 0.95f);
            renderer.rect(fX, y, fw, 2, 0.4f, 0.6f, 0.4f, 1f);
            renderer.rect(fX, y + fh - 2, fw, 2, 0.4f, 0.6f, 0.4f, 1f);
            String display = f.value();
            if (focused) display += "_"; // cursor
            renderer.uiText(null, fX + 12, y + (fh - valH) / 2, display, 15f, 0.93f, 0.94f, 0.97f);
            if (renderer.mouseX() >= fX && renderer.mouseX() <= fX + fw
                    && renderer.mouseY() >= y && renderer.mouseY() <= y + fh
                    && renderer.mouseClicked(0)) {
                focusedField = i;
            }
        }

        updateSettingsFields();

        // ── Actions ───────────────────────────────────────────────
        double bw = 180, bh = 38, by = fY + fields.length * gap + 20;
        boolean saved = button(cx - bw - 10, by, bw, bh, "Apply");
        if (button(cx + 10, by, bw, bh, "Back")) { screen = Screen.MENU; return; }
        if (saved) applySettings();
        if (renderer.keyPressed(LwjglRenderer.KEY_ESCAPE)) { screen = Screen.MENU; return; }

        String help = "Tab = next field   |   Enter = apply   |   Esc = back";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, help, 13f) / 2, by + bh + 22, help, 13f, 0.5f, 0.52f, 0.58f);
        renderFooterStatus(h);
        renderToasts(w, h);
    }

    private void updateSettingsFields() {
        SettingsField[] fields = { nameField, tickRateField };
        if (renderer.keyPressed(LwjglRenderer.KEY_TAB)) {
            focusedField = (focusedField + 1) % fields.length;
        }
        SettingsField f = fields[focusedField];
        if (renderer.keyPressed(LwjglRenderer.KEY_BACKSPACE) && !f.value().isEmpty()) {
            f.setValue(f.value().substring(0, f.value().length() - 1));
        }
        int c;
        while ((c = renderer.consumeChar()) != 0) {
            if (f.value().length() < FIELD_CAPACITY) f.setValue(f.value() + (char) c);
        }
        if (renderer.keyPressed(LwjglRenderer.KEY_ENTER)) { applySettings(); screen = Screen.MENU; }
    }

    private void applySettings() {
        playerName = nameField.value().isBlank() ? DEFAULT_NAME : nameField.value().trim();
        try {
            localTickRate = Integer.parseInt(tickRateField.value().trim());
            if (localTickRate < 1 || localTickRate > 240) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            localTickRate = DEFAULT_TICK_HZ;
        }
        statusText = "Settings saved";
        addToast("Settings applied");
        saveConfig();
    }

    private static final class SettingsField {
        private final String label;
        private String value;
        SettingsField(String label, String value) { this.label = label; this.value = value; }
        String label() { return label; }
        String value() { return value; }
        void setValue(String value) { this.value = value; }
    }

    // ══════════════════════════════════════════════════════════════
    //  CONTROLS SCREEN (view + rebind action keys)
    // ══════════════════════════════════════════════════════════════
    private void renderControls(int w, int h) {
        renderer.begin(w, h);

        double cx = w / 2.0, top = 44;
        renderer.uiTextBold(null, cx - renderer.uiTextWidth(null, "Controls", 30f, true) / 2, top, "Controls", 30f, 0.94f, 0.84f, 0.36f);
        String hint = "Click a row, then press a key to rebind. Arrows always move too. Esc closes this screen.";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, hint, 13.5f) / 2, top + 44, hint, 13.5f, 0.68f, 0.71f, 0.78f);

        Action[] actions = Action.values();
        double fw = 560, fh = 34, fX = cx - fw / 2, fY = top + 78, gap = 44;
        double rowTextH = renderer.uiTextHeight(null, 14f);
        for (int i = 0; i < actions.length; i++) {
            double y = fY + i * gap;
            boolean active = i == rebindRow;
            if (active)
                renderer.rect(fX, y, fw, fh, 0.2f, 0.35f, 0.25f, 0.95f);
            else
                renderer.rect(fX, y, fw, fh, 0.1f, 0.12f, 0.16f, 0.95f);
            renderer.rect(fX, y, fw, 2, 0.4f, 0.6f, 0.4f, 1f);
            renderer.uiText(null, fX + 14, y + (fh - rowTextH) / 2, actions[i].label, 14f, 0.92f, 0.93f, 0.96f);
            String keyTxt = active ? "press a key..." : renderer.keyName(bind(actions[i]));
            double tw = renderer.uiTextWidth(null, keyTxt, 14f);
            renderer.uiText(null, fX + fw - tw - 14, y + (fh - rowTextH) / 2, keyTxt, 14f,
                    active ? 0.96f : 0.62f, active ? 0.78f : 0.86f, active ? 0.42f : 0.6f);
            if (!active
                    && renderer.mouseX() >= fX && renderer.mouseX() <= fX + fw
                    && renderer.mouseY() >= y && renderer.mouseY() <= y + fh
                    && renderer.mouseClicked(0)) {
                rebindRow = i;
            }
        }

        // ── Rebind: consume any key pressed this frame ────────────
        if (rebindRow >= 0) {
            int k = renderer.consumeKey();
            if (k == LwjglRenderer.KEY_ESCAPE) {
                rebindRow = -1;                       // Esc cancels the rebind, stays on screen
            } else if (k != -1) {
                Action a = actions[rebindRow];
                boolean conflict = false;
                for (Action o : Action.values()) if (o != a && bind(o) == k) conflict = true;
                if (conflict) {
                    addToast("Key already assigned");
                } else {
                    binds.put(a, k);
                    addToast(a.label + " → " + renderer.keyName(k));
                    saveConfig();
                }
                rebindRow = -1;
            }
        }

        // ── Actions ───────────────────────────────────────────────
        double bw = 200, bh = 38, by = fY + actions.length * gap + 18;
        if (button(cx - bw - 10, by, bw, bh, "Reset to defaults")) resetControls();
        if (button(cx + 10, by, bw, bh, "Back")) { rebindRow = -1; screen = Screen.MENU; return; }
        if (renderer.keyPressed(LwjglRenderer.KEY_ESCAPE)) { rebindRow = -1; screen = Screen.MENU; return; }

        String hp = "Esc while rebinding = keep the old bind";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, hp, 13f) / 2, by + bh + 18, hp, 13f, 0.5f, 0.52f, 0.58f);
        renderFooterStatus(h);
        renderToasts(w, h);
    }

    // ══════════════════════════════════════════════════════════════
    //  LOADING SCREEN (handshake + pak download progress)
    // ══════════════════════════════════════════════════════════════
    private void renderLoading(int w, int h) {
        renderer.begin(w, h);

        double cx = w / 2.0, cy = h / 2.0;
        renderer.uiTextBold(null, cx - renderer.uiTextWidth(null, "openRPGator", 34f, true) / 2, cy - 108, "openRPGator", 34f, 0.94f, 0.84f, 0.36f);
        renderer.uiText(null, cx - renderer.uiTextWidth(null, pakStatus, 14.5f) / 2, cy - 52, pakStatus, 14.5f, 0.74f, 0.8f, 0.86f);

        double bw = 440, bh = 30, bx = cx - bw / 2, by = cy - 16;
        renderer.rect(bx, by, bw, bh, 0.1f, 0.12f, 0.16f, 0.95f);
        renderer.rect(bx, by, bw, 2, 0.4f, 0.6f, 0.4f, 1f);
        renderer.rect(bx, by + bh - 2, bw, 2, 0.4f, 0.6f, 0.4f, 1f);

        double barTextH = renderer.uiTextHeight(null, 13.5f);
        if (pakDownloading && pakTotal > 0) {
            double frac = Math.min(1.0, (double) pakReceived / pakTotal);
            renderer.rect(bx + 3, by + 3, (bw - 6) * frac, bh - 6, 0.3f, 0.65f, 0.35f, 0.95f);
            String pct = (int) (frac * 100) + "% (" + (pakReceived / 1024) + "/" + (pakTotal / 1024) + " KiB)";
            renderer.uiText(null, cx - renderer.uiTextWidth(null, pct, 13.5f) / 2, by + (bh - barTextH) / 2, pct, 13.5f, 0.94f, 0.97f, 0.92f);
        } else {
            String waiting = "establishing session...";
            renderer.uiText(null, cx - renderer.uiTextWidth(null, waiting, 13.5f) / 2,
                    by + (bh - barTextH) / 2, waiting, 13.5f, 0.65f, 0.7f, 0.76f);
        }

        String cancel = "ESC = cancel";
        renderer.uiText(null, cx - renderer.uiTextWidth(null, cancel, 13f) / 2, by + bh + 20, cancel, 13f, 0.5f, 0.52f, 0.58f);

        if (renderer.keyPressed(LwjglRenderer.KEY_ESCAPE)) {
            session.disconnect();
            connected = false;
            renderer.clearServerUiFonts();
            screen = Screen.MENU;
        }

        renderFooterStatus(h);
    }

    // ══════════════════════════════════════════════════════════════
    //  GAME SCREEN
    // ══════════════════════════════════════════════════════════════
    private void renderGame(int w, int h) {
        // ── Keyboard → movement ──────────────────────────────────
        // WASD/arrows are screen-relative; convert to world axes for the
        // isometric projection (screen right = world (+1,-1), screen down = world (+1,+1)).
        double sx = 0, sy = 0;
        int actions = 0;
        if (renderer.keyDown(bind(Action.MOVE_RIGHT)) || renderer.keyDown(LwjglRenderer.KEY_RIGHT)) sx += 1;
        if (renderer.keyDown(bind(Action.MOVE_LEFT)) || renderer.keyDown(LwjglRenderer.KEY_LEFT)) sx -= 1;
        if (renderer.keyDown(bind(Action.MOVE_DOWN)) || renderer.keyDown(LwjglRenderer.KEY_DOWN)) sy += 1;
        if (renderer.keyDown(bind(Action.MOVE_UP)) || renderer.keyDown(LwjglRenderer.KEY_UP)) sy -= 1;
        double dx = sx + sy, dy = sy - sx;
        double len = Math.sqrt(dx * dx + dy * dy);
        if (len > 1.0) { dx /= len; dy /= len; }
        if (renderer.keyDown(bind(Action.PRIMARY))) actions |= Input.PRIMARY;
        if (renderer.keyDown(bind(Action.SECONDARY))) actions |= Input.SECONDARY;
        if (renderer.keyDown(bind(Action.INTERACT))) actions |= Input.INTERACT;
        if (renderer.keyDown(bind(Action.INVENTORY))) actions |= Input.INVENTORY;
        if (dx != 0 || dy != 0 || actions != 0) session.input(dx, dy, actions);

        // Client-only toggle: no server input is generated.
        if (renderer.keyPressed(bind(Action.CAMERA_FOLLOW))) {
            cameraFollow = !cameraFollow;
            addToast("Camera follow: " + (cameraFollow ? "ON" : "OFF"));
        }

        // ESC → close dialog first, or return to menu (edge-triggered so one press never does both)
        if (renderer.keyPressed(LwjglRenderer.KEY_ESCAPE)) {
            if (activeDialog != null) { activeDialog = null; }
            else {
                screen = Screen.MENU;
                session.disconnect();
                connected = false;
                hudWidgets = List.of();
                hudStrings = List.of();
                renderer.clearServerUiFonts();
                statusText = "Offline";
                return;
            }
        }

        // A server-provided zoom arrives with MapPacket on the network thread. Apply it here,
        // once, so it locks out auto-fit without fighting the player's later +/- input.
        MapPacket pending = pendingZoom;
        if (pending != null) {
            pendingZoom = null;
            if (pending.hasZoom()) {
                renderer.setZoom(pending.zoom());
                zoomLocked = true;
            } else if (zoomArg == null) {
                // A region without an explicit zoom falls back to the normal auto-fit.
                renderer.setZoom(1.0);
                zoomLocked = false;
            }
        }

        // ── Zoom: +/- keys ───────────────────────────────────────
        if (renderer.keyDown(LwjglRenderer.KEY_EQUAL) || renderer.keyDown(LwjglRenderer.KEY_KP_ADD))
            renderer.setZoom(renderer.zoom() * 1.02);
        if (renderer.keyDown(LwjglRenderer.KEY_MINUS) || renderer.keyDown(LwjglRenderer.KEY_KP_SUBTRACT))
            renderer.setZoom(renderer.zoom() / 1.02);

        // ── Camera ───────────────────────────────────────────────
        Snapshot snap = latestSnapshot.get();
        long now = System.nanoTime();
        List<Snapshot.EntityState> displayed = new ArrayList<>(snap.entities().size());
        Set<Long> seen = new HashSet<>();
        for (Snapshot.EntityState e : snap.entities()) {
            seen.add(e.id());
            SmoothPosition old = smoothPositions.get(e.id());
            double x = e.x(), y = e.y(), elevation = e.elevation();
            if (old != null) {
                double distance = Math.hypot(x - old.x(), y - old.y());
                if (distance <= 4.0) {
                    double dt = Math.max(0.0, Math.min(0.25, (now - old.updatedAt()) / 1_000_000_000.0));
                    double alpha = 1.0 - Math.exp(-dt / 0.075);
                    x = old.x() + (x - old.x()) * alpha;
                    y = old.y() + (y - old.y()) * alpha;
                    elevation = old.elevation() + (elevation - old.elevation()) * alpha;
                }
            }
            smoothPositions.put(e.id(), new SmoothPosition(x, y, elevation, now));
            displayed.add(new Snapshot.EntityState(e.id(), x, y, elevation, e.sprite(), e.scale()));
        }
        smoothPositions.keySet().retainAll(seen);
        snap = new Snapshot(displayed);
        Snapshot.EntityState camTarget = null;
        long myId = localPlayerId.get();
        for (Snapshot.EntityState e : snap.entities()) {
            if (camTarget == null) camTarget = e;
            if (myId > 0 && e.id() == myId) { camTarget = e; break; }
        }
        if (cameraFollow && camTarget != null) renderer.setCamera(camTarget.x(), camTarget.y());
        else if (netMap != null && !cameraFollow) {
            // Follow disabled: keep the last camera position instead of snapping to the player.
        } else if (netMap != null) renderer.setCamera(netMap.width() / 2.0, netMap.height() / 2.0);

        // ── Auto-fit map into view once ──────────────────────────
        if (!zoomLocked && netMap != null && renderer.zoom() <= 1.0) {
            double diag = Math.max(netMap.width(), netMap.height());
            double fit = Math.min(w / (diag * 32.0 + 32), h / (diag * 16.0 + 32));
            renderer.setZoom(Math.max(0.25, Math.min(fit, 4.0)));
        }

        // ── Render ───────────────────────────────────────────────
        renderer.begin(w, h);
        renderer.applyCamera();

        // Tiles — the floor comes ONLY from the server (MapPacket). No connection / no server
        // map → empty game screen; the client never reads a local .rmap for rendering.
        if (netMap != null) {
            for (int y = 0; y < netMap.height(); y++)
                for (int x = 0; x < netMap.width(); x++)
                    renderer.tile(x, y, netMap.tiles()[y * netMap.width() + x]);
        }

        // Entities from snapshots — depth-sorted along the isometric screen Y axis (x + y)
        // so foreground objects occlude entities standing behind them.
        List<Snapshot.EntityState> sorted = new ArrayList<>(snap.entities());
        sorted.sort(Comparator.comparingDouble((Snapshot.EntityState e) -> e.x() + e.y())
                .thenComparingDouble(Snapshot.EntityState::elevation)
                .thenComparingLong(Snapshot.EntityState::id));
        for (Snapshot.EntityState e : sorted) {
            renderer.sprite(e.x(), e.y(), e.elevation(), e.sprite(), e.scale());
        }

        // ── HUD (screen-space overlay) ───────────────────────────
        renderer.resetView();
        double topBarH = 24;
        float topBarPx = 13f;
        double topBarTextY = (topBarH - renderer.uiTextHeight(null, topBarPx)) / 2;
        String title = "openRPGator";
        if (localPlayerId.get() > 0) title += "  #" + localPlayerId.get();
        if (connected) title += "  [connected]";
        renderer.rect(0, 0, w, topBarH, 0.0f, 0.0f, 0.0f, 0.75f);
        renderer.uiText(null, 10, topBarTextY, title, topBarPx, 0.88f, 0.89f, 0.94f);
        renderer.uiText(null, w - renderer.uiTextWidth(null, statusText, topBarPx) - 10, topBarTextY, statusText, topBarPx, 0.52f, 0.84f, 0.56f);

        // ── Host-driven widget overlay (UiLayout kind "layout") ──
        renderWidgets(w, h);
        if (activeDialog == null && renderer.mouseClicked(0))
            handleWidgetClick(w, h, renderer.mouseX(), renderer.mouseY());

        // ── Toast notifications (bottom-right, stacked) ──────────
        renderToasts(w, h);

        // ── Modal dialog overlay ─────────────────────────────────
        if (activeDialog != null) renderDialog(w, h);
    }

    // ── Host-driven widget overlay ─────────────────────────────────
    private void renderWidgets(int w, int h) {
        for (UiWidget wt : hudWidgets) {
            double px = wt.x() * w, py = wt.y() * h, pw = wt.w() * w, ph = wt.h() * h;
            switch (wt.type()) {
                case "panel" -> {
                    if (wt.bg() != null) renderer.rect(px, py, pw, ph,
                            wt.bg()[0], wt.bg()[1], wt.bg()[2], wt.bg().length > 3 ? wt.bg()[3] : 1f);
                }
                case "bar" -> {
                    renderer.rect(px - 2, py - 2, pw + 4, ph + 4, 0f, 0f, 0f, 0.55f);
                    if (wt.back() != null) renderer.rect(px, py, pw, ph,
                            wt.back()[0], wt.back()[1], wt.back()[2], 1f);
                    double frac = wt.max() > 0 ? Math.max(0, Math.min(1, wt.value() / wt.max())) : 0;
                    if (frac > 0 && wt.color() != null) renderer.rect(px, py, pw * frac, ph,
                            wt.color()[0], wt.color()[1], wt.color()[2], 1f);
                }
                case "text" -> {
                    String s = wt.ref() >= 0 && wt.ref() < hudStrings.size() ? hudStrings.get(wt.ref()) : "";
                    if (!s.isEmpty()) {
                        float[] col = wt.color() != null ? wt.color() : new float[]{1, 1, 1};
                        boolean heading = wt.fontSize() >= 16f;
                        renderer.uiText(wt.font(), px, py, s, hudFontPx(wt.fontSize()), heading, col[0], col[1], col[2], 1f);
                    }
                }
                case "button" -> {
                    boolean hover = renderer.mouseX() >= px && renderer.mouseX() <= px + pw
                            && renderer.mouseY() >= py && renderer.mouseY() <= py + ph;
                    if (hover)
                        renderer.rect(px, py, pw, ph, 0.2f, 0.35f, 0.25f, 0.95f);
                    else
                        renderer.rect(px, py, pw, ph, 0.12f, 0.14f, 0.18f, 0.95f);
                    renderer.rect(px, py, pw, 2, 0.4f, 0.6f, 0.4f, 1f);
                    renderer.rect(px, py + ph - 2, pw, 2, 0.4f, 0.6f, 0.4f, 1f);
                    renderer.rect(px, py, 2, ph, 0.4f, 0.6f, 0.4f, 1f);
                    renderer.rect(px + pw - 2, py, 2, ph, 0.4f, 0.6f, 0.4f, 1f);
                    String label = wt.ref() >= 0 && wt.ref() < hudStrings.size() ? hudStrings.get(wt.ref())
                            : (wt.payload() != null && !wt.payload().isEmpty() ? wt.payload() : "");
                    if (!label.isEmpty()) {
                        float btnPx = fitFontSize(wt.font(), label, Math.min(14.5f, hudFontPx(wt.fontSize())), pw - 12, 11f);
                        double tw = renderer.uiTextWidth(wt.font(), label, btnPx);
                        double th = renderer.uiTextHeight(wt.font(), btnPx);
                        renderer.uiText(wt.font(), px + (pw - tw) / 2, py + (ph - th) / 2, label, btnPx, 0.93f, 0.97f, 0.93f);
                    }
                }
                default -> { }
            }
        }
    }

    /**
     * A click on an interactive widget ("button" with a host-chosen {@code cmd}) — routed to the
     * client script when one is loaded (it decides what to do, e.g. {@code ui.send}); otherwise
     * the raw custom command goes straight to the server.
     */
    private void handleWidgetClick(int w, int h, double mx, double my) {
        for (UiWidget wt : hudWidgets) {
            if (!"button".equals(wt.type())) continue;
            double px = wt.x() * w, py = wt.y() * h, pw = wt.w() * w, ph = wt.h() * h;
            if (mx >= px && mx <= px + pw && my >= py && my <= py + ph) {
                if (clientScript.isLoaded()) clientScript.invokeCommand(wt.cmd(), wt.payload());
                else if (wt.cmd() >= 0) session.cmd(wt.cmd(), wt.payload());
                return;
            }
        }
    }

    /** Widget descriptor parsed from the host layout schema (see {@code UiLayout.layout}). */
    private record UiWidget(String type, double x, double y, double w, double h,
                            double value, double max, int ref, float fontSize, float[] color, float[] back, float[] bg,
                            int cmd, String payload, String font) {
        static UiWidget of(Map<String, Object> m) {
            float[] fill = col(m, "color");
            if (fill == null) fill = col(m, "fill"); // bars from the Lua layout use "fill"
            return new UiWidget(str(m, "type"), num(m, "x", 0), num(m, "y", 0), num(m, "w", 0), num(m, "h", 0),
                    num(m, "value", 0), num(m, "max", 1), (int) num(m, "ref", -1),
                    Math.max(8f, (float) num(m, "size", 12)),
                    fill, col(m, "back"), col(m, "bg"),
                    (int) num(m, "cmd", -1), str(m, "value"), str(m, "font"));
        }
        private static double num(Map<String, Object> m, String k, double dflt) {
            Object v = m.get(k);
            return v instanceof Number n ? n.doubleValue() : dflt;
        }
        private static float[] col(Map<String, Object> m, String k) {
            Object v = m.get(k);
            if (!(v instanceof List)) return null;
            float[] out = new float[((List<?>) v).size()];
            int i = 0;
            for (Object o : (List<?>) v) if (o instanceof Number n) out[i++] = n.floatValue();
            if (out.length < 3) return null;
            return out.length == 3 ? new float[]{out[0], out[1], out[2], 1f} : out;
        }
        private static String str(Map<String, Object> m, String k) {
            Object v = m.get(k);
            return v instanceof String s ? s : "";
        }
    }

    // ── Toast rendering ───────────────────────────────────────────
    private void renderToasts(int w, int h) {
        long now = System.currentTimeMillis();
        toasts.removeIf(t -> now - t.timestamp > TOAST_DURATION_MS);
        float toastPx = 13.5f;
        double textH = renderer.uiTextHeight(null, toastPx);
        double th = Math.max(26, textH + 8);
        double y = h - 10;
        for (int i = toasts.size() - 1; i >= 0; i--) {
            ToastRecord t = toasts.get(i);
            float alpha = Math.max(0f, Math.min(1f, (TOAST_DURATION_MS - (now - t.timestamp)) / 1000f));
            double tw = Math.min(w - 20, renderer.uiTextWidth(null, t.text(), toastPx) + 22);
            double tx = w - tw - 10;
            renderer.rect(tx, y - th, tw, th, 0.1f, 0.12f, 0.18f, alpha * 0.9f);
            renderer.uiText(null, tx + 11, y - th + (th - textH) / 2, t.text(), toastPx, 0.95f, 0.93f, 0.58f, alpha);
            y -= th + 6;
        }
    }

    // ── Dialog rendering ──────────────────────────────────────────
    private void renderDialog(int w, int h) {
        ActiveDialog d = activeDialog;
        if (d == null) return;

        float bodyPx = 15f;
        double boxW = Math.max(420, Math.min(w - 80, 620));
        double padX = 20, padTop = 20, padBottom = 18;
        List<String> lines = wrapText(null, d.text(), bodyPx, boxW - padX * 2);
        double lineH = renderer.uiTextHeight(null, bodyPx) + 6;
        int choices = d.choices().size();
        double btnH = 36, btnGap = 8;
        double choicesH = choices > 0 ? 14 + choices * btnH + (choices - 1) * btnGap : 0;
        double boxH = padTop + lines.size() * lineH + choicesH + padBottom;
        double boxX = (w - boxW) / 2.0;
        double boxY = Math.max(28, (h - boxH) / 2.0);

        // Dim overlay
        renderer.rect(0, 0, w, h, 0, 0, 0, 0.6f);
        // Box background
        renderer.rect(boxX, boxY, boxW, boxH, 0.08f, 0.1f, 0.14f, 0.96f);
        // Border
        renderer.rect(boxX, boxY, boxW, 2, 0.5f, 0.52f, 0.58f, 1f);
        renderer.rect(boxX, boxY + boxH - 2, boxW, 2, 0.5f, 0.52f, 0.58f, 1f);
        renderer.rect(boxX, boxY, 2, boxH, 0.5f, 0.52f, 0.58f, 1f);
        renderer.rect(boxX + boxW - 2, boxY, 2, boxH, 0.5f, 0.52f, 0.58f, 1f);

        // Body text (uses active server TrueType font — identical to HP bar — or crisp sans-serif)
        double ty = boxY + padTop;
        for (String line : lines) {
            if (!line.isEmpty()) renderer.uiText(null, boxX + padX, ty, line, bodyPx, 0.93f, 0.94f, 0.97f);
            ty += lineH;
        }

        // Choice buttons
        ty += 14;
        for (int i = 0; i < choices; i++) {
            String label = d.choices().get(i);
            double btnX = boxX + padX, btnW = boxW - padX * 2, btnY = ty + i * (btnH + btnGap);
            boolean hover = renderer.mouseX() >= btnX && renderer.mouseX() <= btnX + btnW
                    && renderer.mouseY() >= btnY && renderer.mouseY() <= btnY + btnH;
            if (hover)
                renderer.rect(btnX, btnY, btnW, btnH, 0.2f, 0.35f, 0.25f, 0.95f);
            else
                renderer.rect(btnX, btnY, btnW, btnH, 0.12f, 0.14f, 0.18f, 0.95f);
            renderer.rect(btnX, btnY, btnW, 1, 0.4f, 0.6f, 0.4f, 1f);
            renderer.rect(btnX, btnY + btnH - 1, btnW, 1, 0.4f, 0.6f, 0.4f, 1f);
            renderer.rect(btnX, btnY, 1, btnH, 0.4f, 0.6f, 0.4f, 1f);
            renderer.rect(btnX + btnW - 1, btnY, 1, btnH, 0.4f, 0.6f, 0.4f, 1f);
            float choicePx = fitFontSize(null, label, 14.5f, btnW - 24, 11f);
            double choiceH = renderer.uiTextHeight(null, choicePx);
            renderer.uiText(null, btnX + 12, btnY + (btnH - choiceH) / 2, label, choicePx, 0.92f, 0.96f, 0.92f);
            if (hover && renderer.mouseClicked(0)) {
                session.dialogResponse(d.dialogId(), i);
                activeDialog = null;
                break;
            }
        }
    }

    // ── UI helpers ────────────────────────────────────────────────
    private static float hudFontPx(float rawSize) {
        return Math.max(12f, Math.min(48f, rawSize * 1.25f));
    }

    private float fitFontSize(String fontName, String text, float targetPx, double maxWidth, float minPx) {
        if (text == null || text.isEmpty() || maxWidth <= 0) return targetPx;
        float px = targetPx;
        while (px > minPx && renderer.uiTextWidth(fontName, text, px) > maxWidth) {
            px -= 1f;
        }
        return Math.max(minPx, px);
    }

    private List<String> wrapText(String fontName, String text, float pxSize, double maxWidth) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        for (String paragraph : text.split("\n", -1)) {
            if (paragraph.isEmpty()) {
                out.add("");
                continue;
            }
            if (renderer.uiTextWidth(fontName, paragraph, pxSize) <= maxWidth) {
                out.add(paragraph);
                continue;
            }
            StringBuilder line = new StringBuilder();
            for (String word : paragraph.split(" ", -1)) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (renderer.uiTextWidth(fontName, candidate, pxSize) <= maxWidth) {
                    line.setLength(0);
                    line.append(candidate);
                } else {
                    if (!line.isEmpty()) {
                        out.add(line.toString());
                        line.setLength(0);
                    }
                    if (renderer.uiTextWidth(fontName, word, pxSize) <= maxWidth) {
                        line.append(word);
                    } else {
                        // Break extra-long words cleanly across lines
                        for (int i = 0; i < word.length(); i++) {
                            char ch = word.charAt(i);
                            if (!line.isEmpty() && renderer.uiTextWidth(fontName, line.toString() + ch, pxSize) > maxWidth) {
                                out.add(line.toString());
                                line.setLength(0);
                            }
                            line.append(ch);
                        }
                    }
                }
            }
            if (!line.isEmpty()) out.add(line.toString());
        }
        return out;
    }

    private void renderFooterStatus(int h) {
        float px = 12.5f;
        renderer.uiText(null, 10, h - renderer.uiTextHeight(null, px) - 6, statusText, px, 0.45f, 0.78f, 0.48f);
    }

    // ── UI button helper ──────────────────────────────────────────
    private boolean button(double x, double y, double w, double h, String label) {
        boolean hover = renderer.mouseX() >= x && renderer.mouseX() <= x + w
                && renderer.mouseY() >= y && renderer.mouseY() <= y + h;
        if (hover)
            renderer.rect(x, y, w, h, 0.2f, 0.35f, 0.25f, 0.95f);
        else
            renderer.rect(x, y, w, h, 0.12f, 0.14f, 0.18f, 0.95f);
        renderer.rect(x, y, w, 2, 0.4f, 0.6f, 0.4f, 1f);
        renderer.rect(x, y + h - 2, w, 2, 0.4f, 0.6f, 0.4f, 1f);
        renderer.rect(x, y, 2, h, 0.4f, 0.6f, 0.4f, 1f);
        renderer.rect(x + w - 2, y, 2, h, 0.4f, 0.6f, 0.4f, 1f);
        float px = fitFontSize(null, label, 14.5f, w - 16, 11f);
        double tw = renderer.uiTextWidth(null, label, px);
        double th = renderer.uiTextHeight(null, px);
        renderer.uiText(null, x + (w - tw) / 2, y + (h - th) / 2, label, px, 0.92f, 0.96f, 0.92f);
        return hover && renderer.mouseClicked(0);
    }

    private void addToast(String text) {
        toasts.add(new ToastRecord(text, System.currentTimeMillis()));
    }

    // ══════════════════════════════════════════════════════════════
    //  LISTENER CALLBACKS (network thread)
    // ══════════════════════════════════════════════════════════════
    @Override public void onConnected(Welcome w) {
        localPlayerId.set(w.entityId());
        connected = true;
        statusText = "Connected #" + w.entityId();
        // The floor map arrives on the wire (MapPacket) — the client reads no local .rmap.
        // Load pak assets received during the handshake (sprites + tiles) into the renderer.
        // Cached paks are added by onPakCached, downloaded ones by onPakDone — both run on the
        // network thread, so read a consistent snapshot under the lock.
        List<Path> paks;
        synchronized (loadedPaks) { paks = new ArrayList<>(loadedPaks); }
        if (!paks.isEmpty()) {
            try {
                pakAssets = PakAssets.fromPaks(paks.toArray(Path[]::new));
                // The GL texture upload must run on the render thread (main loop) — never call
                // OpenGL from the network thread (no GL context here → JVM aborts). We just build
                // the atlas and flag it for the render thread to apply.
                applyAssetsPending.set(true);
                addToast("Assets: " + pakAssets.tileCount() + " tiles, "
                        + pakAssets.spriteCount() + " sprites");
            } catch (Exception e) {
                pakAssets = PakAssets.empty();
                addToast("Asset load error: " + e.getMessage());
            }
        }
        screen = Screen.GAME;
    }

    @Override public void onSnapshot(Snapshot s) { latestSnapshot.set(s); }
    @Override public void onMap(MapPacket m) {
        netMap = m;
        pendingZoom = m;
    }
    @Override public void onFont(Font f) {
        try { renderer.setUiFont(f.name(), f.data()); }
        catch (RuntimeException e) { System.err.println("Font load failed: " + f.name() + ": " + e.getMessage()); }
    }

    @Override public void onScript(Script s) {
        if (clientScript.load(s.name(), s.source()))
            addToast("UI script: " + s.name());
        else
            addToast("UI script error: " + s.name());
    }
    @Override public void onUi(UiLayout u) {
        if (UiLayout.KIND_NOTIFY.equals(u.kind())) {
            addToast(u.bodyText());
        } else if (UiLayout.KIND_DIALOG.equals(u.kind())) {
            activeDialog = new ActiveDialog(u.dialogId(), u.bodyText(), u.choiceTexts());
        } else if (UiLayout.KIND_LAYOUT.equals(u.kind())) {
            // Host-driven widget surface — render the schema as-is, never infer game meaning.
            // A client-side sandbox may re-wrap it (ui.on_layout); without one it passes through.
            clientScript.onLayout(u.layoutWidgets(), u.strings());
            hudStrings = clientScript.renderedStrings();
            hudWidgets = clientScript.renderedWidgets().stream().map(UiWidget::of).toList();
        }
    }
    @Override public void onStatus(String s) {
        statusText = s;
        if (screen == Screen.LOADING) {
            screen = Screen.MENU;
            connected = false;
            renderer.clearServerUiFonts();
        }
    }

    @Override public void onPakStart(long totalBytes) {
        pakTotal = totalBytes;
        pakReceived = 0;
        pakDownloading = totalBytes > 0;
        if (totalBytes == 0) loadedPaks.clear();
        pakStatus = pakDownloading
                ? "Downloading assets (" + (totalBytes / 1024) + " KiB)..."
                : "Connecting, no assets to load...";
    }

    @Override public void onPakProgress(long received, long totalBytes) {
        pakReceived = received;
        pakStatus = "Downloading assets... " + (received * 100 / Math.max(1, totalBytes)) + "%";
    }

    @Override public boolean onPakCached(String name, long size) {
        Path p = cachedPakPath(name);
        if (p == null) return false;
        try {
            if (Files.exists(p) && Files.size(p) == size) {
                // Cached packs are skipped on the wire, so no onPakDone will arrive for them —
                // they must still enter the atlas for tiles/sprites to render.
                synchronized (loadedPaks) {
                    if (!loadedPaks.contains(p)) loadedPaks.add(p);
                }
                return true;
            }
        } catch (IOException e) {
            return false;
        }
        return false;
    }

    @Override public void onPakDone(String name, byte[] data) {
        Path p = cachedPakPath(name);
        if (p == null) return;
        try {
            Files.createDirectories(p.getParent());
            Files.write(p, data);
            synchronized (loadedPaks) { loadedPaks.add(p); }
            pakStatus = "Received " + name;
        } catch (IOException e) {
            addToast("Pak cache error: " + e.getMessage());
        }
    }

    /** Resolves a server-announced pak name to the local cache path; null on unsafe names. */
    private Path cachedPakPath(String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(".."))
            return null;
        return PAK_CACHE_DIR.resolve(name);
    }

}