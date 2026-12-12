"""Verify the Windows packaging toolchain and the isolated LeafDrop AI runtime."""

import ast
import codecs
import importlib.util
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
from urllib.parse import quote
from uuid import uuid4

from PIL import Image
import pytest


ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "packaging"


def _load_packaging_script(name):
    # Load by file so that dependencies still import the PyPI packaging distribution.
    spec = importlib.util.spec_from_file_location(f"leafdrop_{name}", SCRIPTS / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


build_installer = _load_packaging_script("build_installer")
icon_generator = _load_packaging_script("generate_icon")
runtime_runner = _load_packaging_script("runtime_runner")


@pytest.fixture
def packaging_temp_dir():
    """Create a workspace directory with inherited Windows ACLs for compiler subprocesses."""
    root = ROOT / "build" / "test-packaging"
    path = root / uuid4().hex
    build_installer._verify_child(path, ROOT)
    path.mkdir(parents=True)
    try:
        yield path
    finally:
        build_installer._remove_tree(path, root)


def test_runtime_requirements_match_app_dependencies():
    """Keep runtime dependencies identical to the application requirements except pytest."""
    development = (ROOT / "requirements.txt").read_text(encoding="utf-8").splitlines()
    runtime = (SCRIPTS / "requirements-runtime.txt").read_text(encoding="utf-8").splitlines()
    assert runtime == [line for line in development if not line.startswith("pytest>=")]
    assert {"PySide6-Essentials>=6.7.0", "opencv-python-headless>=4.10.0"} <= set(runtime)
    assert not any(line.casefold().startswith(("pytest", "streamlit", "plotly", "rdkit")) for line in runtime)


def test_generate_icon_contains_all_resolutions(packaging_temp_dir):
    """Decode every image in both the generated and packaged icons."""
    output = packaging_temp_dir / "图标 文件夹" / "leafdrop.ico"
    assert icon_generator.generate_icon(str(output)) == output
    expected = {(size, size) for size in (16, 32, 48, 64, 128, 256)}
    for path in (output, icon_generator.DEFAULT_ICON):
        with Image.open(path) as icon:
            assert icon.format == "ICO"
            assert icon.ico.sizes() == expected
            for size in expected:
                image = icon.ico.getimage(size)
                assert image.size == size and image.mode == "RGBA"
                assert image.getpixel((0, 0))[3] == 0


def test_configure_runtime_env_removes_foreign_environment_and_merges_bypasses(packaging_temp_dir):
    """Clear seven foreign settings while preserving each unique proxy bypass."""
    polluted = {
        "PYTHONHOME": str(packaging_temp_dir / "foreign-python"),
        "PYTHONPATH": "foreign-modules",
        "PYTHONSTARTUP": "startup.py",
        "VIRTUAL_ENV": "foreign-venv",
        "CONDA_PREFIX": "foreign-conda",
        "CONDA_DEFAULT_ENV": "base",
        "PYTHONUSERBASE": "user-dependencies",
    }
    incoming = {
        **polluted, "NO_PROXY": "intranet, localhost,intranet", "no_proxy": "EXAMPLE.test, LOCALHOST",
    }
    original = incoming.copy()
    previous_sys_path = sys.path.copy()
    data_dir = packaging_temp_dir / "数据 目录"
    configured = runtime_runner.configure_runtime_env(ROOT, data_dir, incoming)
    assert not polluted.keys() & configured.keys()
    assert configured["PYTHONUTF8"] == "1"
    assert configured["PYTHONIOENCODING"] == "utf-8"
    assert configured["MPLCONFIGDIR"] == str(data_dir / "matplotlib")
    assert configured["XDG_CACHE_HOME"] == str(data_dir / "cache")
    assert configured["QT_ENABLE_HIGHDPI_SCALING"] == "1"
    assert configured["NO_PROXY"] == configured["no_proxy"] == "intranet,localhost,EXAMPLE.test,127.0.0.1"
    assert {path.name for path in data_dir.iterdir() if path.is_dir()} == {"logs", "matplotlib", "cache"}
    assert incoming == original
    assert sys.path == previous_sys_path


@pytest.mark.parametrize("use_local_app_data", [True, False], ids=["local-app-data", "profile-fallback"])
def test_default_data_dir_creates_runtime_folders(packaging_temp_dir, monkeypatch, use_local_app_data):
    """Exercise both the LocalAppData and profile fallback directory layouts."""
    profile = packaging_temp_dir / "用户"
    local_data = packaging_temp_dir / "本地数据"
    monkeypatch.setenv("USERPROFILE", str(profile))
    if use_local_app_data:
        monkeypatch.setenv("LOCALAPPDATA", str(local_data))
        expected = local_data / "LeafDropAI"
    else:
        monkeypatch.delenv("LOCALAPPDATA", raising=False)
        expected = profile / ".leafdrop_ai"
    data_dir = runtime_runner.default_data_dir()
    assert data_dir == expected
    assert {path.name for path in data_dir.iterdir() if path.is_dir()} == {"logs", "matplotlib", "cache"}


def test_runtime_self_check_uses_real_modules_in_isolated_python(packaging_temp_dir):
    """Run the real optical and Qt checks from an isolated Python process."""
    env = build_installer._validation_env(packaging_temp_dir)
    env["QT_QPA_PLATFORM"] = "windows"
    result = subprocess.run(
        [sys.executable, "-I", "-B", "-X", "utf8", str(SCRIPTS / "runtime_runner.py"), "--self-check"],
        cwd=packaging_temp_dir, env=env, capture_output=True, encoding="utf-8", timeout=90,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    output = json.loads(result.stdout)
    assert output["ok"] is True
    assert tuple(output["imports"]) == runtime_runner.SELF_CHECK_MODULES
    assert {
        "cv2", "PIL", "numpy", "scipy", "sklearn", "pandas", "matplotlib",
        "matplotlib.backends.backend_qtagg", "openpyxl", "PySide6.QtWidgets", "PySide6.QtGui",
        "core.contact_angle", "core.formulation_db", "core.optimizer", "core.benchmark",
        "core.camera", "core.report_export", "core.omni_baseline", "ui.main_window", "desktop_app",
        "agent.models", "agent.config_store", "agent.llm_client", "agent.tools",
        "agent.workspace", "agent.orchestrator", "ui.tab_agent",
    } == set(output["imports"])
    assert output["qt_platform"] == "offscreen"
    assert abs(output["theta_avg"] - 90.0) < 1.0
    assert output["annotated_png"] == {"width": 640, "height": 480}
    assert output["reduction_ratio_pct"] == 50.0
    assert abs(output["tilted_theta_avg"] - 76) < 2
    assert abs(abs(output["orientation_correction_deg"]) - 35) < 2
    assert (output["agent_tools"], output["read_only_tools"]) == (21, 7)


def test_stage_allowlist_only_includes_runtime_app_files(packaging_temp_dir):
    """Include Python application modules recursively and exclude build and test files."""
    expected = {
        "desktop_app.py", "README.md", "core/contact_angle.py", "core/nested/optics.py",
        "agent/__init__.py", "agent/tools.py", "agent/nested/actions.py",
        "ui/__init__.py", "ui/main_window.py", "ui/nested/control.py",
        "packaging/runtime_runner.py", "packaging/assets/leafdrop.ico",
    }
    excluded = {
        ".venv/local.py", ".git/index", ".orchestration/notes.md", ".agents/private.py", "tests/test_app.py",
        "build/stage/desktop_app.py", "dist/setup.exe", "launch.bat",
        "core/.venv/local.py", "core/.git/index.py", "core/build/scratch.py", "core/tests/test_internal.py",
        "core/__pycache__/cached.py", "core/measurements.csv", "ui/.orchestration/notes.py",
        "agent/tests/test_agent.py", "agent/__pycache__/cached.py", "agent/config.json",
        "ui/.agents/private.py", "ui/dist/app.py", "ui/tests/test_widget.py",
        "packaging/LeafDropLauncher.cs", "packaging/build_installer.py", "packaging/generate_icon.py",
        "packaging/leafdrop.iss",
    }
    for name in expected | excluded:
        path = packaging_temp_dir / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.touch()
    assert {path.as_posix() for path in build_installer.collect_stage_allowlist(packaging_temp_dir)} == expected

    sources = build_installer.collect_stage_allowlist(ROOT)
    assert all((ROOT / path).is_file() for path in sources)
    assert {
        "desktop_app.py", "README.md", "core/__init__.py", "core/contact_angle.py",
        "core/formulation_db.py", "core/optimizer.py", "core/benchmark.py", "core/camera.py", "core/report_export.py",
        "ui/main_window.py", "ui/tab_vision.py", "ui/tab_calibration.py", "ui/tab_optimizer.py", "ui/tab_benchmark.py",
        "ui/tab_adjuvant.py", "ui/tab_agent.py", "ui/agent_workspace.py", "core/omni_baseline.py",
        "agent/workspace_actions.py", "agent/workspace_analysis.py", "agent/config_store.py",
        "agent/workspace.py", "agent/orchestrator.py", "agent/tools.py", "agent/models.py", "agent/llm_client.py",
        "packaging/runtime_runner.py", "packaging/assets/leafdrop.ico",
    } <= {path.as_posix() for path in sources}


def test_shipping_sources_are_portable_and_native(packaging_temp_dir):
    files = build_installer.collect_stage_allowlist(ROOT)
    assert {p.relative_to(ROOT) for p in (ROOT / "agent").rglob("*.py")} <= set(files)
    forbidden = ("streamlit", "plotly", "http.server", "flask", "fastapi", "webbrowser", "qtwebengine")
    for path in files:
        target = packaging_temp_dir / path
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / path, target)
        if path.suffix != ".py":
            continue
        for node in ast.walk(ast.parse(target.read_text(encoding="utf-8-sig"))):
            if isinstance(node, (ast.Import, ast.ImportFrom)):
                names = [a.name.lower() for a in node.names]
                if isinstance(node, ast.ImportFrom):
                    names.append((node.module or "").lower())
                assert not any(bad in name for bad in forbidden for name in names), path
                if path.parts[0] in ("core", "agent"):
                    assert not any(name.startswith(("pyside", "pyqt", "ui.")) for name in names), path
    assert not build_installer.scan_hardcoded_host_paths(
        packaging_temp_dir, (str(ROOT), str(Path.home()), str(Path(sys.base_prefix))),
    )


def test_qt_plugin_layout_survives_stage_cleanup(packaging_temp_dir):
    """Remove development artifacts while retaining the installed Qt plugin tree."""
    import PySide6

    source = Path(PySide6.__file__).parent / "plugins"
    runtime = packaging_temp_dir / "runtime"
    packages = runtime / "Lib/site-packages"
    plugins = packages / "PySide6/plugins"
    shutil.copytree(source, plugins)
    leftovers = [
        runtime / "Scripts/pytest.exe", packages / "_pytest/__init__.py", packages / "pytest.py",
        packages / "pytest-1.dist-info/METADATA", plugins / "__pycache__/fixture.pyc",
        packages / "loose.pyc", runtime / "Lib/saved.pyo",
    ]
    for file in leftovers:
        file.parent.mkdir(parents=True, exist_ok=True)
        file.touch()

    build_installer._clean_runtime(runtime)
    build_installer._verify_qt_plugins(runtime)
    assert all(not file.exists() for file in leftovers)
    assert not (plugins / "__pycache__").exists()
    assert {path.relative_to(plugins) for path in plugins.rglob("*.dll")} == {
        path.relative_to(source) for path in source.rglob("*.dll")
    }


def test_stage_scanner_detects_host_paths_across_text_formats(packaging_temp_dir):
    """Find host paths in raw, encoded, and wheel metadata text."""
    stage = packaging_temp_dir
    host_user = str(stage / "Users" / "Builder")
    host_project = str(stage / "试验 项目" / "LeafDrop")
    sample = (Path(host_user) / "source").as_posix()
    (stage / "from_host.pth").write_text(sample.lower() + "\n", encoding="utf-8-sig")
    (stage / "tool.cfg").write_text(f"path={host_project}", encoding="utf-16")
    (stage / "direct_url.json").write_text(
        json.dumps({"url": f"file:///{quote(host_project + '/pkg.whl')}"}), encoding="utf-8",
    )
    (stage / "escaped.json").write_text(json.dumps({"path": host_project + "\\data"}), encoding="utf-8")
    (stage / "BUILD").write_text(f"base={host_project}\n", encoding="utf-8")
    (stage / "METADATA").write_text(f"Home: {host_user}\n", encoding="utf-8")
    (stage / "RECORD").write_text(f"{host_user}\\installed.py,,\n", encoding="utf-8")
    (stage / "clean.py").write_text('cache_dir = "matplotlib"\n', encoding="utf-8")
    (stage / "binary.bin").write_bytes(sample.encode())
    (stage / "binary.cfg").write_bytes(b"\x01\x00\x02\x00" + sample.encode())
    assert build_installer.scan_hardcoded_host_paths(stage, (host_user, host_project)) == [
        "BUILD", "METADATA", "RECORD", "direct_url.json", "escaped.json", "from_host.pth", "tool.cfg",
    ]


def test_csc_builds_x64_gui_executable(packaging_temp_dir):
    """Compile with C# 5 and inspect the PE format, machine type, and GUI subsystem."""
    output = packaging_temp_dir / "桌面 程序"
    icon = icon_generator.generate_icon(output / "leafdrop.ico")
    launcher = build_installer.compile_launcher(ROOT, output / "LeafDropAI.exe", icon)
    pe = launcher.read_bytes()
    assert pe[:2] == b"MZ"
    header = struct.unpack_from("<I", pe, 0x3C)[0]
    assert pe[header:header + 4] == b"PE\0\0"
    assert struct.unpack_from("<H", pe, header + 4)[0] == 0x8664
    assert struct.unpack_from("<H", pe, header + 24)[0] == 0x020B
    assert struct.unpack_from("<H", pe, header + 24 + 68)[0] == 2


def test_inno_script_has_bom_localized_messages_and_required_entries():
    """Check the installer identity, settings, and Simplified Chinese wizard text."""
    script = (SCRIPTS / "leafdrop.iss").read_bytes()
    assert build_installer.INSTALLER_NAME == "LeafDropAI_Setup_v1.3.1_win64.exe"
    assert script.startswith(codecs.BOM_UTF8)
    text = script.decode("utf-8-sig")
    lines = text.splitlines()
    assert "chinesesimplified.isl" not in text.casefold()
    app_id = "AppId={{7E29C4D1-8A6B-4E93-B5F2-19D84C72E301}}"
    assert [line for line in lines if line.startswith("AppId=")] == [app_id]
    assert {
        '#define MyAppName "LeafDrop AI"', '#define MyAppVersion "1.3.1"',
        '#define MyAppPublisher "LeafDrop AI Team"', '#define MyAppExeName "LeafDropAI.exe"', app_id,
        "ArchitecturesAllowed=x64compatible", "ArchitecturesInstallIn64BitMode=x64compatible",
        "PrivilegesRequired=lowest", "PrivilegesRequiredOverridesAllowed=dialog",
        r"DefaultDirName={autopf}\LeafDropAI", "DefaultGroupName=LeafDrop AI",
        "DisableProgramGroupPage=yes", "DisableWelcomePage=no",
        r"OutputDir=..\dist", f"OutputBaseFilename={Path(build_installer.INSTALLER_NAME).stem}",
        r"SetupIconFile=assets\leafdrop.ico", r"UninstallDisplayIcon={app}\{#MyAppExeName}",
        "VersionInfoDescription=LeafDrop AI 原生 Windows 桌面应用",
        "Compression=lzma2/ultra64", "SolidCompression=yes", "WizardStyle=modern",
        "[Languages]", 'Name: "chinesesimplified"; MessagesFile: "compiler:Default.isl"',
        "[LangOptions]", "LanguageName=简体中文", "LanguageID=$0804",
        "[Messages]", "WelcomeLabel1=欢迎使用 [name] 安装向导", "WizardSelectDir=选择安装位置",
        "WizardSelectTasks=选择附加任务", "WizardReady=准备安装", "WizardInstalling=正在安装",
        "FinishedHeadingLabel=[name] 安装完成", "ButtonCancel=取消", "ConfirmUninstall=确定要卸载 %1 及其所有组件吗？",
        "[Tasks]", 'Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："',
        "[Files]", r'Source: "..\build\stage\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs',
        "[Icons]", r'Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"',
        r'Name: "{group}\卸载 {#MyAppName}"; Filename: "{uninstallexe}"',
        r'Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"; Tasks: desktopicon',
        "[Run]", r'Filename: "{app}\{#MyAppExeName}"; Description: "立即运行 {#MyAppName}"; Flags: nowait postinstall skipifsilent',
    } <= set(lines)


def test_iscc_checks_syntax_with_output_disabled(packaging_temp_dir):
    """Compile the real Inno Setup script without emitting an installer."""
    packaging = packaging_temp_dir / "packaging"
    assets = packaging / "assets"
    assets.mkdir(parents=True)
    script = packaging / "leafdrop.iss"
    shutil.copy2(SCRIPTS / script.name, script)
    shutil.copy2(icon_generator.DEFAULT_ICON, assets)
    stage = packaging_temp_dir / "build" / "stage"
    stage.mkdir(parents=True)
    shutil.copy2(ROOT / "desktop_app.py", stage)

    result = subprocess.run(
        [str(build_installer.find_iscc()), "/O-", str(script)],
        cwd=packaging_temp_dir, env={**os.environ, "TEMP": str(packaging_temp_dir), "TMP": str(packaging_temp_dir)},
        capture_output=True, encoding="utf-8", errors="replace", timeout=60,
    )
    assert result.returncode == 0, result.stdout + result.stderr
    assert not list((packaging_temp_dir / "dist").glob("*.exe"))
