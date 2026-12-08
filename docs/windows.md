# Windows Guide

**openRPGator** natively supports Windows 10 and Windows 11 (`x86_64` and `arm64`) for the
desktop OpenGL client, headless dedicated server, Swing server admin console, map editor, script
editor, and `.pak` asset packer.

## Running a prebuilt Windows release

### Self-contained `.exe` bundle (`openRPGator-windows-x86_64.zip`)

No Java installation is required — the bundle ships with a trimmed Java 21 runtime shared across all
launchers:

- `openRPGator-Client.exe` (or `openRPGator.exe`) — Desktop OpenGL game client with built-in local server
- `openRPGator-Server.exe` — Headless dedicated server CLI (UTF-8 console output)
- `openRPGator-ServerAdmin.exe` — Native Windows graphical server admin console
- `openRPGator-MapEditor.exe` — Desktop `.rmap` map & Lua editor
- `openRPGator-ScriptEditor.exe` — Standalone Lua script editor
- `openRPGator-PakTool.exe` — `.pak` asset packer CLI

Run the demo dedicated server from PowerShell or Command Prompt:

```powershell
.\openRPGator-Server.exe --data-dir examples --port 27800 --tick-rate 20
```

Then launch `openRPGator-Client.exe` and connect to `127.0.0.1:27800` (or click **Local Server** to
host `%USERPROFILE%\.openrpgator\data\host` directly).

### Portable JVM bundle (`openRPGator-windows-*-portable.zip`)

Requires **Java 21+** (for example [Eclipse Temurin 21](https://adoptium.net/)). Use the root
`openRPGator-*.bat` scripts, which enable UTF-8 console output (`chcp 65001`) automatically.

## Building from source on Windows

Requirements:

- **JDK 21** (`x64` or `arm64`, including `jlink` and `jpackage` for `.exe` bundles)
- **Gradle 8.9+**

LWJGL Windows natives (`natives-windows` / `natives-windows-arm64`) are detected automatically when
building on Windows — no `-PlwjglNatives` flag is required.

```powershell
# Run all JVM unit tests (skip Android module when Android SDK is not installed)
gradle --no-daemon test -PskipAndroid

# Build portable .zip + self-contained .exe bundle into dist\
powershell -ExecutionPolicy Bypass -File scripts\build-windows.ps1
```

To cross-build a portable Windows ARM64 archive from an x64 host:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-windows.ps1 -Arch arm64 -PortableOnly -SkipTests
```

## Shared data directory on Windows

All Windows tools store configuration, cached `.pak` files, and default host content under:

```text
%USERPROFILE%\.openrpgator\
├── client.properties
├── server.properties
├── paks\                  # cached remote asset packs
└── data\
    └── host\              # drop *.rmap / regions\*.rmap / *.pak / fonts\ here
```

## Windows notes & troubleshooting

- **Non-ASCII Windows usernames (e.g. Cyrillic) when building with Gradle:** Gradle 8.x test
  workers can fail to resolve `GradleWorkerMain` if `GRADLE_USER_HOME` contains non-ASCII
  characters. `scripts\build-windows.ps1` sets `GRADLE_USER_HOME` to
  `C:\Users\Public\openrpgator-gradle` automatically when needed; when running `gradle` directly,
  set `$env:GRADLE_USER_HOME = "C:\Users\Public\openrpgator-gradle"`.
- **HiDPI displays (125% / 150% / 200% scaling):** `LwjglRenderer` converts GLFW screen cursor
  coordinates into OpenGL framebuffer pixels automatically so menus, dialogs, and HUD buttons align
  accurately at any Windows display scale.
- **Windows Defender Firewall:** When hosting a dedicated server for LAN/internet players, allow
  inbound TCP traffic on your configured port (default `27800` for dedicated server, `27991` for
  the client's built-in local server).
