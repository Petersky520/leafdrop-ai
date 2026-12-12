# LeafDrop AI

[简体中文](README.md) · English

**LeafDrop AI** is a local-first toolkit for leaf-surface wetting measurement and green pesticide formulation research. It measures droplet contact angles from side-view photos, screens green adjuvants, runs multi-objective Bayesian optimization of formulations, back-tests strategies, and tracks calibration evidence. Core calculations run locally. The optional AI assistant sends requests to the configured provider.

Current release: **v1.6.0** (Windows desktop and Android).

| Directory | Platform | Stack |
| --- | --- | --- |
| [`windows/`](windows) | Native Windows desktop app | Python 3.12, PySide6 (Qt 6), embedded Matplotlib, `opencv-python-headless` |
| [`android/`](android) | Native Android app (API 26+) | Kotlin, Jetpack Compose (Material 3), CameraX, Canvas |

A companion cross-harness Agent Skill (Codex, Antigravity, DeepSeek Harness, Claude Code, Gemini CLI, Cursor) with a pure `numpy` + `Pillow` offline CLI lives in a separate repository: <https://github.com/Petersky520/leafdrop-ai-skill>.

## Leaf droplet analysis

[Download release 0.1.0](https://github.com/Petersky520/leafdrop-ai/releases/tag/0.1.0) for Windows x64 or Android. Both packages identify the app as v1.6.0.

On Android, open 拍测 → 实时相机 → 单拍即测 or choose a photo. On Windows, use Ctrl+1 to open a photo or capture a USB camera frame. Green leaf images show candidate counts, projected coverage, size distribution and grid variation in the same view. Side-view silhouettes use contact-angle fitting. Override automatic routing before capture if needed.

Review highlights and overlapping leaves before interpreting the results. Physical sizes require a reference scale. Projected coverage alone cannot establish retention or efficacy. Export a local HTML report or ask the configured assistant to interpret the summary.

## Features (both platforms)

- **Contact-angle measurement**: 360° automatic baseline detection (landscape, portrait, upside-down), four fit methods (ellipse tangent, Taubin circle, θ/2 height-width, local polynomial), sub-pixel contours, dynamic spreading curves from image sequences or video.
- **Oblique-view correction**: spherical-cap perspective inversion for camera pitch 4°–32°. Larger pitch or images without a side-view leaf baseline fall back to a top-down spreading reference, which **never writes a contact angle into the formulation table**.
- **Green adjuvant screening**: 32 adjuvants and wall materials (including 5 high-risk legacy controls), crop-surface wettability profiles, replacement ranking.
- **Multi-objective Bayesian optimization**: Gaussian-process models, EHVI-MC and ParEGO acquisition, Pareto front, response surfaces.
- **Four-strategy leakage-free back-test** (MOBO, RSM, OFAT, Random) and an **equivalent-deposition field ledger** for pesticide-reduction scenarios.
- **Two-layer calibration**: 15 geometric synthetic targets plus physical instrument pairs with Bland–Altman statistics. The two layers are never mixed.
- **Built-in data-analysis assistant** (OpenAI-compatible and Gemini-native protocols, 21 tools, mutating actions gated by explicit confirmation). API keys are stored encrypted: Windows DPAPI on desktop, AndroidKeyStore (AES-GCM) on Android, never in plain text.
- Self-contained HTML, CSV and Excel/Markdown reports with HTML escaping and spreadsheet-formula-injection protection.

> The built-in formulation tables are demonstration data derived from published typical process windows. Replace them with real laboratory measurements before drawing research conclusions.

## Windows desktop (`windows/`)

```powershell
cd windows
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe desktop_app.py                 # launch the GUI
.\.venv\Scripts\python.exe desktop_app.py --smoke-test    # offscreen end-to-end self-check (6 modules)
.\.venv\Scripts\python.exe -m pytest tests -q             # full test suite
```

Building the installer (`packaging/build_installer.py`) additionally needs Inno Setup 6 and a standalone CPython 3.12; see [`windows/README.md`](windows/README.md).

## Android (`android/`)

Requires Microsoft JDK 17 and Android SDK Platform 36. Create `local.properties` with your SDK path, then:

```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
```

Release signing reads a local, untracked `keystore.properties`; see [`android/README.md`](android/README.md).

## Repository hygiene

Build outputs, virtual environments, signing keystores, `keystore.properties`, `local.properties`, installers and APKs are intentionally **not** tracked.
