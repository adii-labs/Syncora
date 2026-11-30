# Contributing to Syncora

Thank you for your interest in contributing to **Syncora**!

## How to Contribute
1. **Fork** the repository and create a feature branch (`git checkout -b feat/your-feature`).
2. Keep the **PC Server (`pc-server/`)** lightweight with zero mandatory third-party dependencies (optional packages go in `pc-server/requirements.txt`).
3. Maintain the official **Syncora dark-mode UI palette** (`#070b14` background, `#0f172a` surfaces, `#06b6d4` cyan + `#6366f1` indigo accents).
4. Test your changes locally before opening a Pull Request with a clear description.

## Good First Issues
- Adding QR code scanner directly inside `MainActivity.kt` (CameraX + ML Kit).
- Adding keyboard layout presets & media remote cards in `web-client/phone.html`.
- Adding Linux/macOS native input backends alongside Windows `win_input.py`.
