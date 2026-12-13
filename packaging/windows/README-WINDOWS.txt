openRPGator for Windows
=======================

Quick start (self-contained .exe bundle — no Java installation required)
------------------------------------------------------------------------
1. Start the server:
   - Graphical admin console: run openRPGator-ServerAdmin.exe
   - Command-line dedicated server (demo world):
     openRPGator-Server.exe --data-dir examples --port 27800 --tick-rate 20

2. Start the desktop client:
   - Run openRPGator-Client.exe
   - Click "Local Server" to host %USERPROFILE%\.openrpgator\data\host locally,
     or "Connect" to join a running dedicated server (e.g. 127.0.0.1:27800).

3. Authoring tools:
   - Map Editor:    openRPGator-MapEditor.exe
   - Script Editor: openRPGator-ScriptEditor.exe
   - Asset Packer:  openRPGator-PakTool.exe pack --root <dir> --out <file.pak>

Portable JVM bundle (.bat launchers)
------------------------------------
If you downloaded the portable JVM archive (openRPGator-windows-*-portable.zip),
install Java 21+ (e.g. Eclipse Temurin 21) and launch via the *.bat scripts in
the root folder.

Data directory
--------------
Client config, cached packs, and default host files live in:
  %USERPROFILE%\.openrpgator\
  %USERPROFILE%\.openrpgator\data\host\

Default controls
----------------
  WASD / Arrows  Move (screen-relative)
  J / K          Primary / Secondary action
  L              Interact with NPCs, chests, triggers
  I              Inventory
  C              Toggle camera follow
  + / -          Zoom in / out
  Esc            Back / Menu

Full documentation: https://github.com/vavassxx/openRPGator
