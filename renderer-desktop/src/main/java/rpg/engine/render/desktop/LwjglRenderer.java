package rpg.engine.render.desktop;

import rpg.engine.render.Renderer;
import rpg.engine.pak.PakImage;
import org.lwjgl.glfw.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.BufferUtils;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE;
import static org.lwjgl.system.MemoryStack.stackPush;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.awt.Font;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.font.TextLayout;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * LWJGL/GLFW immediate-mode renderer with dynamic window sizing,
 * orthographic projection, camera, bitmap text, filled rectangles
 * and mouse input.
 */
public final class LwjglRenderer implements Renderer {

    private static final int TILE_HW = 16;
    private static final int TILE_HH = 8;

    // ── Key constants ─────────────────────────────────────────────
    public static final int KEY_W = GLFW_KEY_W, KEY_A = GLFW_KEY_A,
            KEY_S = GLFW_KEY_S, KEY_D = GLFW_KEY_D;
    public static final int KEY_UP = GLFW_KEY_UP, KEY_DOWN = GLFW_KEY_DOWN,
            KEY_LEFT = GLFW_KEY_LEFT, KEY_RIGHT = GLFW_KEY_RIGHT;
    public static final int KEY_C = GLFW_KEY_C;
    public static final int KEY_J = GLFW_KEY_J, KEY_K = GLFW_KEY_K,
            KEY_L = GLFW_KEY_L, KEY_I = GLFW_KEY_I;
    public static final int KEY_EQUAL = GLFW_KEY_EQUAL, KEY_MINUS = GLFW_KEY_MINUS;
    public static final int KEY_KP_ADD = GLFW_KEY_KP_ADD, KEY_KP_SUBTRACT = GLFW_KEY_KP_SUBTRACT;
    public static final int KEY_ESCAPE = GLFW_KEY_ESCAPE,
            KEY_ENTER = GLFW_KEY_ENTER,
            KEY_BACKSPACE = GLFW_KEY_BACKSPACE,
            KEY_TAB = GLFW_KEY_TAB;

    private long window;
    private volatile boolean closed;
    private int fbw = 1280, fbh = 720;
    private int winW = 1280, winH = 720;
    private int logicalW = 1280, logicalH = 720;

    private double camX, camY;
    private double zoom = 1.0;

    // ── Pak-backed textures (tiles by map tile id; sprites keyed by sprite name) ──
    private static final int MAX_TEXT_CACHE = 512;
    private int[] tileTex = new int[0];
    private int[] spriteTex = new int[0];
    private int[] spriteTexW = new int[0];
    private int[] spriteTexH = new int[0];
    private Map<String, Integer> spriteIndex = new HashMap<>();
    private final Font bundledUiFont = loadBundledUiFont();
    private final Font fallbackSystemFont = new Font(Font.SANS_SERIF, Font.PLAIN, 14);
    private final Map<String, Font> uiFonts = new ConcurrentHashMap<>();
    private volatile String activeServerFontName;
    private final Queue<String> invalidatedFonts = new ConcurrentLinkedQueue<>();
    private final Map<String, TextTexture> textCache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, TextTexture> eldest) {
            if (size() > MAX_TEXT_CACHE) {
                glDeleteTextures(eldest.getValue().tex());
                return true;
            }
            return false;
        }
    };
    private final BufferedImage metricsImage = new BufferedImage(1, 1, BufferedImage.TYPE_BYTE_GRAY);
    private final Graphics2D metricsGraphics = createMetricsGraphics(metricsImage);
    private record TextTexture(int tex, double width, double height, double offsetX, double offsetY) {}
    private record ResolvedFont(Font font, String key) {}

    private static Graphics2D createMetricsGraphics(BufferedImage img) {
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        return g;
    }

    private static Font loadBundledUiFont() {
        try (InputStream in = LwjglRenderer.class.getResourceAsStream("/rpg/engine/render/desktop/fonts/GoogleSans-Regular.ttf")) {
            if (in != null) return Font.createFont(Font.TRUETYPE_FONT, in);
        } catch (Exception ignored) {}
        try {
            Set<String> installed = new HashSet<>(java.util.Arrays.asList(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
            for (String preferred : new String[]{
                    "Segoe UI", "Inter", "Noto Sans", "Ubuntu", "Cantarell", "Roboto", "SF Pro Text", "Liberation Sans"
            }) {
                if (installed.contains(preferred)) return new Font(preferred, Font.PLAIN, 14);
            }
        } catch (Exception ignored) {}
        return new Font(Font.SANS_SERIF, Font.PLAIN, 14);
    }

    private GLFWWindowSizeCallback winSizeCb;
    private GLFWFramebufferSizeCallback fbSizeCb;
    private GLFWKeyCallback keyCb;
    private GLFWCharCallback charCb;
    private GLFWMouseButtonCallback mouseBtnCb;
    private GLFWCursorPosCallback cursorPosCb;

    private final boolean[] keys = new boolean[GLFW_KEY_LAST + 1];
    private final boolean[] keyEdge = new boolean[GLFW_KEY_LAST + 1];
    private final boolean[] mouseBtn = new boolean[GLFW_MOUSE_BUTTON_LAST + 1];
    private final boolean[] mouseBtnEdge = new boolean[GLFW_MOUSE_BUTTON_LAST + 1];
    private double mouseX, mouseY;
    private int pendingChar;

    // ── 5×7 bitmap font, row-major, bits 4..0 = cols 4..0 ─────────
    // ASCII 32..126, then the Cyrillic А..Я (0x0410..0x042F) and а..я (0x0430..0x044F);
    // lowercase naturally reuses the uppercase glyphs (standard for a 5×7 font). Ё/ё render as Е.
    private static final int FONT_FIRST = 32, FONT_LAST = 126;
    private static final int FONT_ASCII_COUNT = FONT_LAST - FONT_FIRST + 1;   // 95
    private static final int CYR_INDEX = FONT_ASCII_COUNT;                    // 95
    private static final int CYR_LOWER_INDEX = CYR_INDEX + 32;                // 127
    private static final int FONT_SIZE = CYR_LOWER_INDEX + 32;                // 159
    private static final byte[][] FONT = buildFont();

    public LwjglRenderer(int w, int h, String title) {
        if (!glfwInit()) throw new IllegalStateException("GLFW init failed");
        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_RESIZABLE, GLFW_TRUE);
        window = glfwCreateWindow(w, h, title, 0, 0);
        if (window == 0) { glfwTerminate(); throw new IllegalStateException("window creation failed"); }
        glfwMakeContextCurrent(window);
        org.lwjgl.opengl.GL.createCapabilities();
        glfwSwapInterval(1);

        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);

        winSizeCb = GLFWWindowSizeCallback.create((win, width, height) -> {
            winW = width;
            winH = height;
        });
        glfwSetWindowSizeCallback(window, winSizeCb);

        fbSizeCb = GLFWFramebufferSizeCallback.create((win, width, height) -> { fbw = width; fbh = height; });
        glfwSetFramebufferSizeCallback(window, fbSizeCb);

        keyCb = GLFWKeyCallback.create((win, key, scancode, action, mods) -> {
            if (key >= 0 && key <= GLFW_KEY_LAST) {
                keys[key] = (action != GLFW_RELEASE);
                if (action == GLFW_PRESS) keyEdge[key] = true;
            }
        });
        glfwSetKeyCallback(window, keyCb);

        charCb = GLFWCharCallback.create((win, codepoint) -> {
            if ((codepoint >= 32 && codepoint < 127)
                    || (codepoint >= 0x0410 && codepoint <= 0x044F)
                    || codepoint == 0x0401 || codepoint == 0x0451) {
                pendingChar = codepoint;
            }
        });
        glfwSetCharCallback(window, charCb);

        mouseBtnCb = GLFWMouseButtonCallback.create((win, button, action, mods) -> {
            if (button >= 0 && button <= GLFW_MOUSE_BUTTON_LAST) {
                boolean pressed = (action == GLFW_PRESS);
                mouseBtnEdge[button] = pressed && !mouseBtn[button];
                mouseBtn[button] = pressed;
            }
        });
        glfwSetMouseButtonCallback(window, mouseBtnCb);

        cursorPosCb = GLFWCursorPosCallback.create((win, x, y) -> {
            // GLFW reports cursor position in logical window coordinates, matching glOrtho(0, winW, winH, 0).
            mouseX = x;
            mouseY = y;
        });
        glfwSetCursorPosCallback(window, cursorPosCb);

        try (MemoryStack stack = stackPush()) {
            IntBuffer wb = stack.mallocInt(1), hb = stack.mallocInt(1);
            glfwGetWindowSize(window, wb, hb);
            if (wb.get(0) > 0) winW = wb.get(0);
            if (hb.get(0) > 0) winH = hb.get(0);
            glfwGetFramebufferSize(window, wb, hb);
            if (wb.get(0) > 0) fbw = wb.get(0);
            if (hb.get(0) > 0) fbh = hb.get(0);
        }

        glfwShowWindow(window);
    }

    // ── Lifecycle ──────────────────────────────────────────────────
    public boolean shouldClose() { return closed || (window != 0 && glfwWindowShouldClose(window)); }
    public boolean isClosed() { return closed; }
    public void poll() {
        resetEdges();
        if (!closed) glfwPollEvents();
    }

    /** Blocks briefly for OS/window events (e.g. while minimized on Windows) without busy-spinning. */
    public void waitEventsTimeout(double seconds) {
        if (!closed) glfwWaitEventsTimeout(seconds);
    }

    private String title = "";
    public void setTitle(String t) { if (!t.equals(title)) { title = t; glfwSetWindowTitle(window, t); } }

    @Override public void begin(int width, int height) {
        logicalW = Math.max(1, width);
        logicalH = Math.max(1, height);
        int vpW = fbw > 0 ? fbw : logicalW;
        int vpH = fbh > 0 ? fbh : logicalH;
        glViewport(0, 0, vpW, vpH);
        glClearColor(0.06f, 0.06f, 0.07f, 1f);
        glClear(GL_COLOR_BUFFER_BIT);
        glMatrixMode(GL_PROJECTION);
        glLoadIdentity();
        glOrtho(0, logicalW, logicalH, 0, -1, 1);
        glMatrixMode(GL_MODELVIEW);
        glLoadIdentity();
        flushInvalidatedFonts();
    }

    @Override public void end() { glfwSwapBuffers(window); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (window != 0) {
            deleteTextures(tileTex);
            deleteTextures(spriteTex);
            for (TextTexture tt : textCache.values()) glDeleteTextures(tt.tex());
        }
        tileTex = new int[0];
        spriteTex = new int[0];
        textCache.clear();
        metricsGraphics.dispose();
        if (keyCb != null) keyCb.free();
        if (charCb != null) charCb.free();
        if (winSizeCb != null) winSizeCb.free();
        if (fbSizeCb != null) fbSizeCb.free();
        if (mouseBtnCb != null) mouseBtnCb.free();
        if (cursorPosCb != null) cursorPosCb.free();
        if (window != 0) glfwDestroyWindow(window);
        window = 0;
        glfwTerminate();
    }

    // ── Camera / zoom ─────────────────────────────────────────────
    public void setCamera(double wx, double wy) { camX = wx; camY = wy; }
    public void setZoom(double z) { zoom = Math.max(0.25, Math.min(z, 4.0)); }
    public double zoom() { return zoom; }

    public void applyCamera() {
        double camSx = (camX - camY) * TILE_HW * zoom;
        double camSy = (camX + camY) * TILE_HH * zoom;
        glTranslated(logicalW * 0.5 - camSx, logicalH * 0.33 - camSy, 0);
    }

    /** Resets the modelview to identity so screen-space HUD can be drawn after applyCamera. */
    public void resetView() {
        glMatrixMode(GL_MODELVIEW);
        glLoadIdentity();
    }

    // ── Renderer interface ────────────────────────────────────────

    /** Installs a server-provided TTF/OTF for custom UI text (safe to call from the network thread). */
    public void setUiFont(String name, byte[] data) {
        if (name == null || data == null || data.length == 0) return;
        try {
            Font f = Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(data));
            uiFonts.put(name, f);
            activeServerFontName = name;
            invalidatedFonts.add(name);
        } catch (Exception e) { throw new IllegalArgumentException("Invalid font " + name, e); }
    }

    /** Clears server-streamed fonts on disconnect so client menus return cleanly to the bundled UI font. */
    public void clearServerUiFonts() {
        activeServerFontName = null;
        for (String name : uiFonts.keySet()) invalidatedFonts.add(name);
        uiFonts.clear();
    }

    private ResolvedFont resolveUiFont(String fontName, String sampleText) {
        Font chosen = null;
        String key = "__bundled__";
        if (fontName != null && !fontName.isEmpty()) {
            Font exact = uiFonts.get(fontName);
            if (exact != null) {
                chosen = exact;
                key = fontName;
            }
        }
        if (chosen == null) {
            String srv = activeServerFontName;
            if (srv != null) {
                Font serverFont = uiFonts.get(srv);
                if (serverFont != null) {
                    chosen = serverFont;
                    key = srv;
                }
            }
        }
        if (chosen == null) {
            chosen = bundledUiFont;
            key = "__bundled__";
        }
        if (sampleText != null && !sampleText.isEmpty() && chosen.canDisplayUpTo(sampleText) != -1) {
            // Fall back to bundled Google Sans Text (full Latin + Cyrillic + punctuation), then system composite font.
            if (chosen != bundledUiFont && bundledUiFont.canDisplayUpTo(sampleText) == -1) {
                chosen = bundledUiFont;
                key = "__bundled__";
            } else if (fallbackSystemFont.canDisplayUpTo(sampleText) == -1) {
                chosen = fallbackSystemFont;
                key = "__sys__";
            }
        }
        return new ResolvedFont(chosen, key);
    }

    private static String normalizeLine(String text) {
        if (text.indexOf('\r') >= 0) text = text.replace("\r", "");
        if (text.indexOf('\t') >= 0) text = text.replace("\t", "    ");
        return text;
    }

    private double dpiScale() {
        if (winW > 0 && fbw > 0) {
            double s = (double) fbw / winW;
            if (Double.isFinite(s)) return Math.max(1.0, Math.min(3.0, s));
        }
        return 1.0;
    }

    private void flushInvalidatedFonts() {
        String name;
        while ((name = invalidatedFonts.poll()) != null) {
            String prefix = name + "\u0000";
            var it = textCache.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (e.getKey().startsWith(prefix)) {
                    glDeleteTextures(e.getValue().tex());
                    it.remove();
                }
            }
        }
    }

    private static void deleteTextures(int[] ids) {
        if (ids == null) return;
        for (int id : ids) if (id != 0) glDeleteTextures(id);
    }

    /** Draws crisp supersampled UI text in logical pixels using the requested font, active server font, or bundled UI font. */
    public void uiText(String fontName, double x, double y, String text, float pxSize, float r, float g, float b) {
        uiText(fontName, x, y, text, pxSize, false, r, g, b, 1f);
    }

    /** Draws crisp supersampled UI text with alpha modulation (ideal for fading toasts and overlays). */
    public void uiText(String fontName, double x, double y, String text, float pxSize, float r, float g, float b, float alpha) {
        uiText(fontName, x, y, text, pxSize, false, r, g, b, alpha);
    }

    /** Draws crisp bold supersampled UI text (ideal for titles and primary headings). */
    public void uiTextBold(String fontName, double x, double y, String text, float pxSize, float r, float g, float b) {
        uiText(fontName, x, y, text, pxSize, true, r, g, b, 1f);
    }

    /** Draws crisp supersampled UI text with optional bold weight and alpha modulation. */
    public void uiText(String fontName, double x, double y, String text, float pxSize, boolean bold,
                       float r, float g, float b, float alpha) {
        if (text == null || text.isEmpty() || alpha <= 0.005f) return;
        if (text.indexOf('\n') >= 0) {
            double lh = uiTextHeight(fontName, pxSize, bold) + 3.0;
            double cy = y;
            for (String line : text.split("\n", -1)) {
                String clean = normalizeLine(line);
                if (!clean.isEmpty()) {
                    ResolvedFont rf = resolveUiFont(fontName, clean);
                    uiTextLine(rf.font(), rf.key(), x, cy, clean, pxSize, bold, r, g, b, alpha);
                }
                cy += lh;
            }
            return;
        }
        String clean = normalizeLine(text);
        if (clean.isEmpty()) return;
        ResolvedFont rf = resolveUiFont(fontName, clean);
        uiTextLine(rf.font(), rf.key(), x, y, clean, pxSize, bold, r, g, b, alpha);
    }

    private void uiTextLine(Font base, String fontKey, double x, double y, String text, float pxSize, boolean bold,
                            float r, float g, float b, float alpha) {
        float clampedPx = Math.max(8f, Math.min(96f, pxSize));
        double dpi = dpiScale();
        int dpiPct = (int) Math.round(dpi * 100.0);
        int pxKey = Math.round(clampedPx * 10f);
        // Color is applied via glColor4f against a white alpha-mask texture, so textures are shared across colors.
        String key = fontKey + "\u0000" + (bold ? "B" : "R") + "\u0000" + pxKey + "\u0000" + dpiPct + "\u0000" + text;
        TextTexture tt = textCache.get(key);
        if (tt == null) {
            int style = bold ? Font.BOLD : Font.PLAIN;
            int ss = dpi >= 2.0 ? 2 : 4;
            Font probeFont = base.deriveFont(style, (float) (clampedPx * dpi));
            metricsGraphics.setFont(probeFont);
            TextLayout probeLayout = new TextLayout(text, probeFont, metricsGraphics.getFontRenderContext());
            double estW = Math.ceil(probeLayout.getAdvance()) + 6;
            double estH = Math.ceil(metricsGraphics.getFontMetrics().getHeight()) + 6;
            if (estW * ss > 4096 || estH * ss > 1024) ss = 2;
            if (estW * ss > 4096 || estH * ss > 1024) ss = 1;

            double hiScale = dpi * ss;
            Font hiFont = base.deriveFont(style, (float) (clampedPx * hiScale));
            metricsGraphics.setFont(hiFont);
            var fm = metricsGraphics.getFontMetrics();
            TextLayout layout = new TextLayout(text, hiFont, metricsGraphics.getFontRenderContext());
            Rectangle2D visual = layout.getBounds();

            int padPx = 2;
            int padHi = padPx * ss;
            double minX = Math.min(0.0, visual.getMinX());
            double maxX = Math.max(layout.getAdvance(), visual.getMaxX());
            double fmAscent = fm.getAscent();
            double ascent = Math.max(fmAscent, -visual.getMinY());
            double descent = Math.max(fm.getDescent(), visual.getMaxY());

            int outW = Math.max(1, (int) Math.ceil((maxX - minX) / ss) + padPx * 2);
            int outH = Math.max(1, (int) Math.ceil((ascent + descent) / ss) + padPx * 2);
            int hiW = outW * ss;
            int hiH = outH * ss;

            BufferedImage hi = new BufferedImage(hiW, hiH, BufferedImage.TYPE_BYTE_GRAY);
            Graphics2D g2 = hi.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g2.setColor(Color.WHITE);
            // Vector outline fill at 4x bypasses low-ppem FreeType hinting dropouts (holes in thin strokes).
            g2.fill(layout.getOutline(AffineTransform.getTranslateInstance(padHi - minX, padHi + ascent)));
            g2.dispose();

            byte[] hiData = ((DataBufferByte) hi.getRaster().getDataBuffer()).getData();
            ByteBuffer buf = BufferUtils.createByteBuffer(outW * outH * 4);
            int area = ss * ss;
            double effGamma = clampedPx <= 16f ? 0.72 : Math.min(0.92, 0.72 + (clampedPx - 16f) * 0.015);
            for (int oy = 0; oy < outH; oy++) {
                int baseY = oy * ss;
                for (int ox = 0; ox < outW; ox++) {
                    int sum = 0;
                    int baseX = ox * ss;
                    for (int sy = 0; sy < ss; sy++) {
                        int row = (baseY + sy) * hiW + baseX;
                        for (int sx = 0; sx < ss; sx++) sum += hiData[row + sx] & 0xFF;
                    }
                    int a;
                    if (sum == 0) {
                        a = 0;
                    } else if (sum >= 255 * area) {
                        a = 255;
                    } else {
                        double aNorm = sum / (255.0 * area);
                        a = Math.min(255, (int) Math.round(Math.pow(aNorm, effGamma) * 255.0));
                    }
                    // Store pure white RGB with computed alpha so no dark fringe ever appears on thin strokes.
                    buf.put((byte) 0xFF).put((byte) 0xFF).put((byte) 0xFF).put((byte) a);
                }
            }
            buf.flip();

            int tex = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, tex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, outW, outH, 0, GL_RGBA, GL_UNSIGNED_BYTE, buf);
            glBindTexture(GL_TEXTURE_2D, 0);

            double offsetX = (padHi - minX) / hiScale;
            double offsetY = (padHi + (ascent - fmAscent)) / hiScale;
            tt = new TextTexture(tex, outW / dpi, outH / dpi, offsetX, offsetY);
            textCache.put(key, tt);
        }

        // Snap to physical framebuffer pixels so the 4x-supersampled texture samples 1:1 with zero blur.
        double drawX = Math.round((x - tt.offsetX()) * dpi) / dpi;
        double drawY = Math.round((y - tt.offsetY()) * dpi) / dpi;
        glEnable(GL_TEXTURE_2D);
        glBindTexture(GL_TEXTURE_2D, tt.tex());
        glColor4f(Math.max(0f, Math.min(1f, r)), Math.max(0f, Math.min(1f, g)),
                Math.max(0f, Math.min(1f, b)), Math.max(0f, Math.min(1f, alpha)));
        glBegin(GL_QUADS);
        glTexCoord2f(0, 0); glVertex2d(drawX, drawY);
        glTexCoord2f(1, 0); glVertex2d(drawX + tt.width(), drawY);
        glTexCoord2f(1, 1); glVertex2d(drawX + tt.width(), drawY + tt.height());
        glTexCoord2f(0, 1); glVertex2d(drawX, drawY + tt.height());
        glEnd();
        glBindTexture(GL_TEXTURE_2D, 0);
        glDisable(GL_TEXTURE_2D);
    }

    public double uiTextWidth(String fontName, String text, float pxSize) {
        return uiTextWidth(fontName, text, pxSize, false);
    }

    public double uiTextWidth(String fontName, String text, float pxSize, boolean bold) {
        if (text == null || text.isEmpty()) return 0;
        float clampedPx = Math.max(8f, Math.min(96f, pxSize));
        int style = bold ? Font.BOLD : Font.PLAIN;
        double maxW = 0;
        for (String line : text.split("\n", -1)) {
            String clean = normalizeLine(line);
            if (clean.isEmpty()) continue;
            Font base = resolveUiFont(fontName, clean).font();
            Font f = base.deriveFont(style, clampedPx);
            metricsGraphics.setFont(f);
            TextLayout layout = new TextLayout(clean, f, metricsGraphics.getFontRenderContext());
            maxW = Math.max(maxW, layout.getAdvance());
        }
        return maxW;
    }

    public double uiTextHeight(String fontName, float pxSize) {
        return uiTextHeight(fontName, pxSize, false);
    }

    public double uiTextHeight(String fontName, float pxSize, boolean bold) {
        Font base = resolveUiFont(fontName, null).font();
        float clampedPx = Math.max(8f, Math.min(96f, pxSize));
        metricsGraphics.setFont(base.deriveFont(bold ? Font.BOLD : Font.PLAIN, clampedPx));
        var fm = metricsGraphics.getFontMetrics();
        return fm.getAscent() + fm.getDescent();
    }

    public void textWithFont(String fontName, double x, double y, String text, int scale, float r, float g, float b) {
        uiText(fontName, x, y, text, Math.max(1, scale) * 8f, r, g, b);
    }

    public double textWidthWithFont(String fontName, String text, int scale) {
        return uiTextWidth(fontName, text, Math.max(1, scale) * 8f);
    }

    /** Uploads pak tile rasters as GL textures; indexes match the tile ids in the map. */
    public void setTileImages(PakImage[] images) {
        deleteTextures(tileTex);
        tileTex = upload(images);
    }

    /** Uploads pak sprite rasters as GL textures, keyed by sprite name (see {@code sprite(*)}). */
    public void setSpriteImages(PakImage[] images, String[] keys) {
        int n = images.length;
        deleteTextures(spriteTex);
        spriteTex = upload(images);
        spriteTexW = new int[n];
        spriteTexH = new int[n];
        spriteIndex = new HashMap<>();
        for (int i = 0; i < n; i++) {
            if (images[i] == null) continue;
            spriteTexW[i] = images[i].width(); spriteTexH[i] = images[i].height();
            if (keys != null && i < keys.length && keys[i] != null) spriteIndex.put(keys[i], i);
        }
    }

    private int[] upload(PakImage[] images) {
        int n = images.length;
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) {
            if (images[i] == null) continue;
            PakImage img = images[i];
            int w = img.width(), h = img.height();
            int id = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            // PakImage is row-major, top row first; OpenGL treats data row 0 as v=0 (the BOTTOM
            // of the texture). Upload rows bottom-to-top so the image's top row lands at v=1 and
            // quads drawn with v=1 at the top vertex render upright.
            ByteBuffer buf = BufferUtils.createByteBuffer(img.bytes());
            int rowBytes = w * 4;
            for (int r = h - 1; r >= 0; r--) buf.put(img.rgba(), r * rowBytes, rowBytes);
            buf.flip();
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, buf);
            ids[i] = id;
        }
        return ids;
    }

    @Override public void tile(int x, int y, int id) {
        double sx = (x - y) * TILE_HW * zoom;
        double sy = (x + y) * TILE_HH * zoom;
        double hw = TILE_HW * zoom, hh = TILE_HH * zoom;
        if (id >= 0 && id < tileTex.length && tileTex[id] != 0) {
            glEnable(GL_TEXTURE_2D);
            glBindTexture(GL_TEXTURE_2D, tileTex[id]);
            glColor3f(1f, 1f, 1f);
            glBegin(GL_QUADS);
            glTexCoord2f(0.5f, 1f); glVertex2d(sx, sy);
            glTexCoord2f(1f, 0.5f); glVertex2d(sx + hw, sy + hh);
            glTexCoord2f(0.5f, 0f); glVertex2d(sx, sy + hh * 2);
            glTexCoord2f(0f, 0.5f); glVertex2d(sx - hw, sy + hh);
            glEnd();
            glDisable(GL_TEXTURE_2D);
        } else {
            glBegin(GL_QUADS);
            glColor3f(0.18f + 0.03f * (id % 3), 0.22f, 0.18f);
            glVertex2d(sx, sy);
            glVertex2d(sx + hw, sy + hh);
            glVertex2d(sx, sy + hh * 2);
            glVertex2d(sx - hw, sy + hh);
            glEnd();
        }
    }

    /**
     * Draws the sprite addressed by {@code key} (a {@code sprite/*} pak entry, e.g. {@code player})
     * at world position {@code (x,y)} with the given elevation. {@code scale} multiplies the
     * sprite's native size; missing keys render as a small marker quad.
     */
    @Override public void sprite(double x, double y, double elevation, String key, double scale) {
        double sx = (x - y) * TILE_HW * zoom;
        double sy = (x + y) * TILE_HH * zoom - elevation * 8 * zoom;
        int idx = key == null ? -1 : spriteIndex.getOrDefault(key, -1);
        int tex = idx >= 0 && idx < spriteTex.length ? spriteTex[idx] : 0;
        int tw = idx >= 0 && idx < spriteTexW.length ? spriteTexW[idx] : 0;
        int th = idx >= 0 && idx < spriteTexH.length ? spriteTexH[idx] : 0;
        if (tex != 0 && th > 0) {
            double w = tw * zoom * scale, h = th * zoom * scale;
            glEnable(GL_TEXTURE_2D);
            glBindTexture(GL_TEXTURE_2D, tex);
            glColor3f(1f, 1f, 1f);
            glBegin(GL_QUADS);
            glTexCoord2f(0f, 1f); glVertex2d(sx - w / 2, sy - h);
            glTexCoord2f(1f, 1f); glVertex2d(sx + w / 2, sy - h);
            glTexCoord2f(1f, 0f); glVertex2d(sx + w / 2, sy);
            glTexCoord2f(0f, 0f); glVertex2d(sx - w / 2, sy);
            glEnd();
            glDisable(GL_TEXTURE_2D);
        } else {
            double hw = 8 * zoom, h = 20 * zoom;
            glBegin(GL_QUADS);
            glColor3f(0.8f, 0.7f, 0.3f);
            glVertex2d(sx - hw, sy - h);
            glVertex2d(sx + hw, sy - h);
            glVertex2d(sx + hw, sy);
            glVertex2d(sx - hw, sy);
            glEnd();
        }
    }

    // ── UI primitives ─────────────────────────────────────────────
    public void rect(double x, double y, double w, double h,
                     float r, float g, float b, float a) {
        glDisable(GL_TEXTURE_2D);
        glColor4f(r, g, b, a);
        glBegin(GL_QUADS);
        glVertex2d(x, y);
        glVertex2d(x + w, y);
        glVertex2d(x + w, y + h);
        glVertex2d(x, y + h);
        glEnd();
    }

    public void text(double x, double y, String text, float r, float g, float b) {
        text(x, y, text, 1, r, g, b);
    }

    public void text(double x, double y, String text, int scale,
                     float r, float g, float b) {
        glDisable(GL_TEXTURE_2D);
        glColor4f(r, g, b, 1f);
        int cx = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n') { cx = 0; y += 8 * scale; continue; }
            byte[] glyph = FONT[fontIndex(ch)];
            for (int row = 0; row < 7; row++) {
                byte bits = glyph[row];
                for (int col = 0; col < 5; col++) {
                    if ((bits & (1 << (4 - col))) != 0) {
                        double px = x + (cx + col) * scale;
                        double py = y + row * scale;
                        glBegin(GL_QUADS);
                        glVertex2d(px, py);
                        glVertex2d(px + scale, py);
                        glVertex2d(px + scale, py + scale);
                        glVertex2d(px, py + scale);
                        glEnd();
                    }
                }
            }
            cx += 6 * scale;
        }
    }

    public double textWidth(String text, int scale) {
        int w = 0, maxW = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') { maxW = Math.max(maxW, w); w = 0; }
            else w += 6 * scale;
        }
        return Math.max(maxW, w);
    }

    public int textHeight(int lines, int scale) { return lines * 8 * scale; }

    // ── Input helpers ─────────────────────────────────────────────
    public boolean keyDown(int glfwKey) { return glfwKey >= 0 && glfwKey <= GLFW_KEY_LAST && keys[glfwKey]; }

    /** True on the frame a key was pressed; consumed on read (one shot per press). */
    public boolean keyPressed(int glfwKey) {
        if (glfwKey >= 0 && glfwKey <= GLFW_KEY_LAST && keyEdge[glfwKey]) {
            keyEdge[glfwKey] = false;
            return true;
        }
        return false;
    }

    /** Consumes and returns the first key pressed this frame (edge), or -1 — for "press a key" rebinding. */
    public int consumeKey() {
        for (int i = 0; i <= GLFW_KEY_LAST; i++) {
            if (keyEdge[i]) {
                keyEdge[i] = false;
                return i;
            }
        }
        return -1;
    }

    private static final Map<Integer, String> KEY_NAMES = buildKeyNames();
    private static Map<Integer, String> buildKeyNames() {
        Map<Integer, String> m = new HashMap<>();
        for (int c = 0; c < 26; c++) m.put(GLFW_KEY_A + c, String.valueOf((char) ('A' + c)));
        for (int c = 0; c < 10; c++) m.put(GLFW_KEY_0 + c, String.valueOf((char) ('0' + c)));
        m.put(GLFW_KEY_UP, "UP"); m.put(GLFW_KEY_DOWN, "DOWN");
        m.put(GLFW_KEY_LEFT, "LEFT"); m.put(GLFW_KEY_RIGHT, "RIGHT");
        m.put(GLFW_KEY_SPACE, "Space"); m.put(GLFW_KEY_ENTER, "Enter"); m.put(GLFW_KEY_TAB, "Tab");
        m.put(GLFW_KEY_ESCAPE, "Esc"); m.put(GLFW_KEY_BACKSPACE, "Backspace"); m.put(GLFW_KEY_DELETE, "Delete");
        m.put(GLFW_KEY_LEFT_SHIFT, "LShift"); m.put(GLFW_KEY_RIGHT_SHIFT, "RShift");
        m.put(GLFW_KEY_LEFT_CONTROL, "LCtrl"); m.put(GLFW_KEY_RIGHT_CONTROL, "RCtrl");
        m.put(GLFW_KEY_LEFT_ALT, "LAlt"); m.put(GLFW_KEY_RIGHT_ALT, "RAlt");
        m.put(GLFW_KEY_EQUAL, "+"); m.put(GLFW_KEY_MINUS, "-");
        m.put(GLFW_KEY_KP_ADD, "KP+"); m.put(GLFW_KEY_KP_SUBTRACT, "KP-");
        m.put(GLFW_KEY_PERIOD, "."); m.put(GLFW_KEY_COMMA, ",");
        m.put(GLFW_KEY_SLASH, "/"); m.put(GLFW_KEY_SEMICOLON, ";");
        for (int f = 0; f < 12; f++) m.put(GLFW_KEY_F1 + f, "F" + (f + 1));
        return m;
    }

    /** Human-readable name for a GLFW key code ("W", "UP", ...). */
    public String keyName(int glfwKey) { return KEY_NAMES.getOrDefault(glfwKey, "Key " + glfwKey); }

    public boolean mouseDown(int button) {
        return button >= 0 && button <= GLFW_MOUSE_BUTTON_LAST && mouseBtn[button];
    }
    public boolean mouseClicked(int button) {
        if (button >= 0 && button <= GLFW_MOUSE_BUTTON_LAST && mouseBtnEdge[button]) {
            mouseBtnEdge[button] = false;
            return true;
        }
        return false;
    }
    public double mouseX() { return mouseX; }
    public double mouseY() { return mouseY; }

    /** Returns the next typed character (ASCII 32..126), consumed on read; 0 if none. */
    public int consumeChar() {
        int c = pendingChar;
        pendingChar = 0;
        return c;
    }

    public boolean isFocused() { return glfwGetWindowAttrib(window, GLFW_FOCUSED) == GLFW_TRUE; }
    public int framebufferWidth() { return fbw; }
    public int framebufferHeight() { return fbh; }
    public int windowWidth() { return winW; }
    public int windowHeight() { return winH; }

    /** Returns the GLFW window handle (for external cursor configuration if needed). */
    public long windowHandle() { return window; }

    private void resetEdges() {
        for (int i = 0; i < mouseBtnEdge.length; i++) mouseBtnEdge[i] = false;
        for (int i = 0; i < keyEdge.length; i++) keyEdge[i] = false;
    }

    // ── Font data ─────────────────────────────────────────────────
    /** Maps a character to its glyph slot: ASCII, Cyrillic А..Я / а..я, Ё/ё → Е, typographic
     * punctuation → ASCII, else '?'. */
    private static int fontIndex(char ch) {
        if (ch >= FONT_FIRST && ch <= FONT_LAST) return ch - FONT_FIRST;
        if (ch >= 0x0410 && ch <= 0x042F) return CYR_INDEX + (ch - 0x0410);
        if (ch >= 0x0430 && ch <= 0x044F) return CYR_LOWER_INDEX + (ch - 0x0430);
        if (ch == 0x0401 || ch == 0x0451) return CYR_INDEX + ('Е' - 0x0410); // Ё/ё render as Е
        switch (ch) {
            case '\u2013': case '\u2014': return '-' - FONT_FIRST;           // – — → -
            case '\u2018': case '\u2019': return '\'' - FONT_FIRST;          // ' ' → '
            case '\u201C': case '\u201D': case '\u201E': return '"' - FONT_FIRST; // " " „ → "
            case '\u00AB': return '<' - FONT_FIRST;                          // « → <
            case '\u00BB': return '>' - FONT_FIRST;                          // » → >
            case '\u2026': return '.' - FONT_FIRST;                          // … → .
            case '\u00A0': return ' ' - FONT_FIRST;                          // nbsp → space
            default: break;
        }
        return '?' - FONT_FIRST;
    }

    private static byte[][] buildFont() {
        byte[][] f = new byte[FONT_SIZE][7];
        // space (32)
        f[0] = new byte[]{0x00,0x00,0x00,0x00,0x00,0x00,0x00};
        // ! (33)
        f[1] = new byte[]{0x04,0x04,0x04,0x04,0x04,0x00,0x04};
        // " (34)
        f[2] = new byte[]{0x0A,0x0A,0x00,0x00,0x00,0x00,0x00};
        // # (35)
        f[3] = new byte[]{0x0A,0x0A,0x1F,0x0A,0x1F,0x0A,0x0A};
        // $ (36)
        f[4] = new byte[]{0x04,0x0F,0x14,0x0E,0x05,0x1E,0x04};
        // % (37)
        f[5] = new byte[]{0x18,0x19,0x02,0x04,0x08,0x13,0x03};
        // & (38)
        f[6] = new byte[]{0x0C,0x12,0x14,0x08,0x15,0x12,0x0D};
        // ' (39)
        f[7] = new byte[]{0x04,0x04,0x08,0x00,0x00,0x00,0x00};
        // ( (40)
        f[8] = new byte[]{0x02,0x04,0x08,0x08,0x08,0x04,0x02};
        // ) (41)
        f[9] = new byte[]{0x08,0x04,0x02,0x02,0x02,0x04,0x08};
        // * (42)
        f[10] = new byte[]{0x00,0x04,0x15,0x0E,0x15,0x04,0x00};
        // + (43)
        f[11] = new byte[]{0x00,0x04,0x04,0x1F,0x04,0x04,0x00};
        // , (44)
        f[12] = new byte[]{0x00,0x00,0x00,0x00,0x00,0x04,0x08};
        // - (45)
        f[13] = new byte[]{0x00,0x00,0x00,0x1F,0x00,0x00,0x00};
        // . (46)
        f[14] = new byte[]{0x00,0x00,0x00,0x00,0x00,0x00,0x04};
        // / (47)
        f[15] = new byte[]{0x00,0x01,0x02,0x04,0x08,0x10,0x00};
        // 0-9 (48-57)
        f[16] = new byte[]{0x0E,0x11,0x13,0x15,0x19,0x11,0x0E};
        f[17] = new byte[]{0x04,0x0C,0x04,0x04,0x04,0x04,0x0E};
        f[18] = new byte[]{0x0E,0x11,0x01,0x02,0x04,0x08,0x1F};
        f[19] = new byte[]{0x1F,0x02,0x04,0x02,0x01,0x11,0x0E};
        f[20] = new byte[]{0x02,0x06,0x0A,0x12,0x1F,0x02,0x02};
        f[21] = new byte[]{0x1F,0x10,0x1E,0x01,0x01,0x11,0x0E};
        f[22] = new byte[]{0x06,0x08,0x10,0x1E,0x11,0x11,0x0E};
        f[23] = new byte[]{0x1F,0x01,0x02,0x04,0x08,0x08,0x08};
        f[24] = new byte[]{0x0E,0x11,0x11,0x0E,0x11,0x11,0x0E};
        f[25] = new byte[]{0x0E,0x11,0x11,0x0F,0x01,0x02,0x0C};
        // : (58)
        f[26] = new byte[]{0x00,0x00,0x04,0x00,0x00,0x04,0x00};
        // ; (59)
        f[27] = new byte[]{0x00,0x00,0x04,0x00,0x00,0x04,0x08};
        // < (60)
        f[28] = new byte[]{0x02,0x04,0x08,0x10,0x08,0x04,0x02};
        // = (61)
        f[29] = new byte[]{0x00,0x00,0x1F,0x00,0x1F,0x00,0x00};
        // > (62)
        f[30] = new byte[]{0x08,0x04,0x02,0x01,0x02,0x04,0x08};
        // ? (63)
        f[31] = new byte[]{0x0E,0x11,0x01,0x02,0x04,0x00,0x04};
        // @ (64)
        f[32] = new byte[]{0x0E,0x11,0x15,0x1D,0x15,0x01,0x1E};
        // A-Z (65-90)
        f[33] = new byte[]{0x0E,0x11,0x11,0x1F,0x11,0x11,0x11};
        f[34] = new byte[]{0x1E,0x11,0x11,0x1E,0x11,0x11,0x1E};
        f[35] = new byte[]{0x0E,0x11,0x10,0x10,0x10,0x11,0x0E};
        f[36] = new byte[]{0x1E,0x11,0x11,0x11,0x11,0x11,0x1E};
        f[37] = new byte[]{0x1F,0x10,0x10,0x1E,0x10,0x10,0x1F};
        f[38] = new byte[]{0x1F,0x10,0x10,0x1E,0x10,0x10,0x10};
        f[39] = new byte[]{0x0E,0x11,0x10,0x17,0x11,0x11,0x0F};
        f[40] = new byte[]{0x11,0x11,0x11,0x1F,0x11,0x11,0x11};
        f[41] = new byte[]{0x0E,0x04,0x04,0x04,0x04,0x04,0x0E};
        f[42] = new byte[]{0x07,0x02,0x02,0x02,0x02,0x12,0x0C};
        f[43] = new byte[]{0x11,0x12,0x14,0x18,0x14,0x12,0x11};
        f[44] = new byte[]{0x10,0x10,0x10,0x10,0x10,0x10,0x1F};
        f[45] = new byte[]{0x11,0x1B,0x15,0x15,0x11,0x11,0x11};
        f[46] = new byte[]{0x11,0x19,0x15,0x13,0x11,0x11,0x11};
        f[47] = new byte[]{0x0E,0x11,0x11,0x11,0x11,0x11,0x0E};
        f[48] = new byte[]{0x1E,0x11,0x11,0x1E,0x10,0x10,0x10};
        f[49] = new byte[]{0x0E,0x11,0x11,0x11,0x15,0x12,0x0D};
        f[50] = new byte[]{0x1E,0x11,0x11,0x1E,0x14,0x12,0x11};
        f[51] = new byte[]{0x0E,0x11,0x10,0x0E,0x01,0x11,0x0E};
        f[52] = new byte[]{0x1F,0x04,0x04,0x04,0x04,0x04,0x04};
        f[53] = new byte[]{0x11,0x11,0x11,0x11,0x11,0x11,0x0E};
        f[54] = new byte[]{0x11,0x11,0x11,0x11,0x0A,0x0A,0x04};
        f[55] = new byte[]{0x11,0x11,0x11,0x15,0x15,0x1B,0x11};
        f[56] = new byte[]{0x11,0x11,0x0A,0x04,0x0A,0x11,0x11};
        f[57] = new byte[]{0x11,0x11,0x0A,0x04,0x04,0x04,0x04};
        f[58] = new byte[]{0x1F,0x01,0x02,0x04,0x08,0x10,0x1F};
        // [ (91)
        f[59] = new byte[]{0x0E,0x08,0x08,0x08,0x08,0x08,0x0E};
        // \ (92)
        f[60] = new byte[]{0x00,0x10,0x08,0x04,0x02,0x01,0x00};
        // ] (93)
        f[61] = new byte[]{0x0E,0x02,0x02,0x02,0x02,0x02,0x0E};
        // ^ (94)
        f[62] = new byte[]{0x04,0x0A,0x11,0x00,0x00,0x00,0x00};
        // _ (95)
        f[63] = new byte[]{0x00,0x00,0x00,0x00,0x00,0x00,0x1F};
        // ` (96)
        f[64] = new byte[]{0x08,0x04,0x02,0x00,0x00,0x00,0x00};
        // a-z (97-122)
        f[65] = new byte[]{0x00,0x00,0x0E,0x01,0x0F,0x11,0x0F};
        f[66] = new byte[]{0x10,0x10,0x16,0x19,0x11,0x11,0x1E};
        f[67] = new byte[]{0x00,0x00,0x0E,0x10,0x10,0x11,0x0E};
        f[68] = new byte[]{0x01,0x01,0x0D,0x13,0x11,0x11,0x0F};
        f[69] = new byte[]{0x00,0x00,0x0E,0x11,0x1F,0x10,0x0E};
        f[70] = new byte[]{0x06,0x09,0x08,0x1E,0x08,0x08,0x08};
        f[71] = new byte[]{0x00,0x0F,0x11,0x11,0x0F,0x01,0x0E};
        f[72] = new byte[]{0x10,0x10,0x16,0x19,0x11,0x11,0x11};
        f[73] = new byte[]{0x04,0x00,0x0C,0x04,0x04,0x04,0x0E};
        f[74] = new byte[]{0x02,0x00,0x06,0x02,0x02,0x12,0x0C};
        f[75] = new byte[]{0x10,0x10,0x12,0x14,0x18,0x14,0x12};
        f[76] = new byte[]{0x0C,0x04,0x04,0x04,0x04,0x04,0x0E};
        f[77] = new byte[]{0x00,0x00,0x1A,0x15,0x15,0x11,0x11};
        f[78] = new byte[]{0x00,0x00,0x16,0x19,0x11,0x11,0x11};
        f[79] = new byte[]{0x00,0x00,0x0E,0x11,0x11,0x11,0x0E};
        f[80] = new byte[]{0x00,0x00,0x1E,0x11,0x1E,0x10,0x10};
        f[81] = new byte[]{0x00,0x00,0x0D,0x13,0x0F,0x01,0x01};
        f[82] = new byte[]{0x00,0x00,0x16,0x19,0x10,0x10,0x10};
        f[83] = new byte[]{0x00,0x00,0x0E,0x10,0x0E,0x01,0x1E};
        f[84] = new byte[]{0x08,0x08,0x1E,0x08,0x08,0x09,0x06};
        f[85] = new byte[]{0x00,0x00,0x11,0x11,0x11,0x13,0x0D};
        f[86] = new byte[]{0x00,0x00,0x11,0x11,0x11,0x0A,0x04};
        f[87] = new byte[]{0x00,0x00,0x11,0x11,0x15,0x15,0x0A};
        f[88] = new byte[]{0x00,0x00,0x11,0x0A,0x04,0x0A,0x11};
        f[89] = new byte[]{0x00,0x00,0x11,0x11,0x0F,0x01,0x0E};
        f[90] = new byte[]{0x00,0x00,0x1F,0x02,0x04,0x08,0x1F};
        // { (123)
        f[91] = new byte[]{0x02,0x04,0x04,0x08,0x04,0x04,0x02};
        // | (124)
        f[92] = new byte[]{0x04,0x04,0x04,0x00,0x04,0x04,0x04};
        // } (125)
        f[93] = new byte[]{0x08,0x04,0x04,0x02,0x04,0x04,0x08};
        // ~ (126)
        f[94] = new byte[]{0x00,0x04,0x08,0x1F,0x08,0x04,0x00};

        // ── Cyrillic А..Я (0x0410..0x042F), 5×7; lowercase а..я reuses the same glyphs ──
        byte[][] cyr = new byte[][]{
            // А  Б  В  Г  Д  Е  Ж  З  И  Й  К  Л  М  Н  О  П
            {0x0E,0x11,0x11,0x1F,0x11,0x11,0x11},
            {0x1E,0x10,0x16,0x19,0x11,0x11,0x1E},
            {0x1E,0x11,0x11,0x1E,0x11,0x11,0x1E},
            {0x1F,0x10,0x10,0x10,0x10,0x10,0x10},
            {0x0E,0x11,0x11,0x11,0x11,0x0A,0x1F},
            {0x1F,0x10,0x10,0x1E,0x10,0x10,0x1F},
            {0x11,0x0A,0x04,0x04,0x04,0x0A,0x11},
            {0x0E,0x11,0x01,0x02,0x01,0x11,0x0E},
            {0x11,0x11,0x13,0x15,0x19,0x11,0x11},
            {0x0A,0x11,0x13,0x15,0x19,0x11,0x11},
            {0x11,0x12,0x14,0x18,0x14,0x12,0x11},
            {0x03,0x05,0x09,0x09,0x11,0x11,0x11},
            {0x11,0x1B,0x15,0x15,0x11,0x11,0x11},
            {0x11,0x11,0x11,0x1F,0x11,0x11,0x11},
            {0x0E,0x11,0x11,0x11,0x11,0x11,0x0E},
            {0x1F,0x11,0x11,0x11,0x11,0x11,0x11},
            // Р  С  Т  У  Ф  Х  Ц  Ч  Ш  Щ  Ъ  Ы  Ь  Э  Ю  Я
            {0x1E,0x11,0x11,0x1E,0x10,0x10,0x10},
            {0x0E,0x11,0x10,0x10,0x10,0x11,0x0E},
            {0x1F,0x04,0x04,0x04,0x04,0x04,0x04},
            {0x11,0x11,0x0A,0x04,0x04,0x04,0x04},
            {0x04,0x0E,0x15,0x15,0x15,0x0E,0x04},
            {0x11,0x11,0x0A,0x04,0x0A,0x11,0x11},
            {0x11,0x11,0x11,0x11,0x11,0x12,0x1F},
            {0x11,0x11,0x11,0x0F,0x01,0x01,0x01},
            {0x15,0x15,0x15,0x15,0x15,0x15,0x1F},
            {0x15,0x15,0x15,0x15,0x15,0x14,0x1F},
            {0x1E,0x02,0x02,0x02,0x0E,0x09,0x0E},
            {0x11,0x11,0x11,0x1F,0x11,0x11,0x0E},
            {0x01,0x01,0x01,0x0F,0x11,0x11,0x0E},
            {0x0E,0x11,0x01,0x0F,0x01,0x11,0x0E},
            {0x1E,0x19,0x19,0x19,0x19,0x19,0x1E},
            {0x0F,0x11,0x11,0x0F,0x05,0x09,0x11},
        };
        System.arraycopy(cyr, 0, f, CYR_INDEX, cyr.length);
        System.arraycopy(cyr, 0, f, CYR_LOWER_INDEX, cyr.length);
        return f;
    }
}