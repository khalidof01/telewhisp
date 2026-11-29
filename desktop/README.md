# Hamsa for Windows

Built automatically by GitHub Actions (job "windows" in main.yml):
the Android page `app/src/main/assets/index.html` is copied into `desktop/app/` and wrapped with Electron.

Output (artifact **hamsa-windows**):
- `Hamsa-Setup-x.y.z.exe` - installer (Start menu + desktop shortcut)
- `Hamsa-Portable-x.y.z.exe` - runs without installing

The .exe is not code-signed, so Windows SmartScreen shows "Windows protected your PC" the first time:
click "More info" then "Run anyway".
