"""Build a self-contained Windows runtime and compile the LeafDrop AI installer."""

import argparse
import codecs
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from urllib.parse import unquote
from uuid import uuid4


PROJECT_ROOT = Path(__file__).resolve().parents[1]
INSTALLER_NAME = "LeafDropAI_Setup_v1.3.1_win64.exe"
ICON_PATH = Path("packaging/assets/leafdrop.ico")
RUNNER_PATH = Path("packaging/runtime_runner.py")
EXCLUDED_PATH_PARTS = {".venv", ".git", ".orchestration", ".agents", "tests", "__pycache__", "build", "dist"}

_BINARY_SUFFIXES = {
    ".a", ".bin", ".bmp", ".dll", ".exe", ".gif", ".ico", ".jpg", ".jpeg", ".lib", ".npz",
    ".pdb", ".png", ".pyc", ".pyd", ".pyo", ".qm", ".so", ".ttf", ".webp", ".whl", ".zip",
}
_PATH_SEPARATORS = re.compile(r"[/\\]+")
_BINARY_CONTROLS = re.compile(r"[\x00-\x08\x0e-\x1f\x7f]")
_JSON_STRING = re.compile(r'"(?:[^"\\\r\n]|\\.)*"')


def collect_stage_allowlist(project_root: Path) -> list[Path]:
    """List the project-relative application files required by the Windows stage."""
    project_root = project_root.resolve()
    sources = [Path("desktop_app.py"), Path("README.md"), RUNNER_PATH, ICON_PATH]
    for package in ("core", "agent", "ui"):
        for path in (project_root / package).rglob("*.py"):
            relative = path.relative_to(project_root)
            if EXCLUDED_PATH_PARTS.intersection(part.casefold() for part in relative.parts):
                continue
            if path.is_file() and path.resolve().is_relative_to(project_root / package):
                sources.append(relative)
    return sorted(sources)


def _read_text(path: Path) -> str | None:
    contents = path.read_bytes()
    encoding = "utf-8-sig"
    if contents.startswith((codecs.BOM_UTF16_LE, codecs.BOM_UTF16_BE)):
        encoding = "utf-16"
    elif b"\x00" in contents[:512]:
        # ASCII portions of BOM-less UTF-16 paths have a NUL in each high byte.
        sample = contents[:512]
        for candidate, high_bytes in (("utf-16-le", sample[1::2]), ("utf-16-be", sample[::2])):
            if high_bytes.count(0) > len(high_bytes) // 2:
                encoding = candidate
                break
        else:
            return None
    try:
        text = contents.decode(encoding)
    except UnicodeDecodeError:
        return None
    return None if _BINARY_CONTROLS.search(text) else text


def _normalized_path_text(value: str) -> str:
    return _PATH_SEPARATORS.sub("/", unquote(value)).casefold()


def _contains_host_path(contents: str, needles: set[str]) -> bool:
    normalized = _normalized_path_text(contents)
    if any(needle in normalized for needle in needles):
        return True
    if "\\u" in contents:
        for match in _JSON_STRING.finditer(contents):
            if "\\u" not in match[0]:
                continue
            try:
                value = json.loads(match[0])
            except json.JSONDecodeError:
                continue
            if any(needle in _normalized_path_text(value) for needle in needles):
                return True
    return False


def scan_hardcoded_host_paths(stage_dir: Path, forbidden_fragments: tuple[str, ...]) -> list[str]:
    """Report staged text files containing paths from the build machine."""
    needles = {_normalized_path_text(fragment) for fragment in forbidden_fragments if fragment}
    if not needles:
        return []
    matches = []
    for path in stage_dir.rglob("*"):
        if path.suffix.casefold() in _BINARY_SUFFIXES or not path.is_file():
            continue
        contents = _read_text(path)
        if contents is not None and _contains_host_path(contents, needles):
            matches.append(path.relative_to(stage_dir).as_posix())
    return sorted(matches)


def _find_tool(name: str, *locations: Path) -> Path:
    for path in locations:
        if path.is_file():
            return path
    if on_path := shutil.which(name):
        return Path(on_path).resolve()
    raise FileNotFoundError(f"Could not find {name}. Checked {', '.join(map(str, locations))} and PATH.")


def _windows_dir() -> Path:
    return Path(os.environ.get("WINDIR") or os.environ["SYSTEMROOT"])


def _base_python_dir() -> Path:
    if override := os.environ.get("LEAFDROP_BASE_PYTHON"):
        source = Path(override).expanduser().resolve(strict=True)
        candidates = (source.parent if source.is_file() else source,)
    else:
        app_data = Path(os.environ.get("APPDATA") or Path.home() / "AppData/Roaming")
        uv_pythons = Path(os.environ.get("UV_PYTHON_INSTALL_DIR") or app_data / "uv/python")
        candidates = tuple(uv_pythons / f"cpython-{version}-windows-x86_64-none" for version in ("3.12", "3.12.14"))
    for candidate in candidates:
        source = candidate.resolve()
        if (source / "python.exe").is_file() and (source / "python312.dll").is_file():
            return source
    locations = ", ".join(map(str, candidates))
    raise FileNotFoundError(f"No standalone Python 3.12 at {locations}. Set LEAFDROP_BASE_PYTHON to its directory.")


def _verify_child(path: Path, root: Path) -> None:
    target, boundary = path.resolve(), root.resolve()
    if target == boundary or not target.is_relative_to(boundary):
        raise RuntimeError(f"Build path {target} must be inside {boundary}.")


def _remove_tree(path: Path, root: Path) -> None:
    _verify_child(path, root)
    shutil.rmtree(path)


@contextmanager
def _packaging_lock(build_dir: Path):
    """Protect the shared stage and installer publication across build processes."""
    import msvcrt

    lock = build_dir / ".packaging.lock"
    _verify_child(lock, build_dir)
    with lock.open("a+b") as stream:
        stream.seek(0)
        try:
            msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError as error:
            raise RuntimeError(f"Another packaging process holds {lock}.") from error
        yield


def _ignore_python_files(_directory: str, names: list[str]) -> set[str]:
    ignored = {
        "test", "idlelib", "turtledemo", "__pycache__", "externally-managed", "pyvenv.cfg", "site-packages",
    }
    return {name for name in names if name.casefold() in ignored or name.lower().endswith((".pyc", ".pyo"))}


def _install_runtime_dependencies(project_root: Path, python: Path) -> None:
    uv = _find_tool("uv.exe", Path.home() / ".local/bin/uv.exe")
    command = [
        str(uv), "pip", "install", "--python", str(python), "--link-mode", "copy",
        "-r", str(project_root / "packaging/requirements-runtime.txt"),
    ]
    options = {"cwd": project_root, "stdout": subprocess.PIPE, "stderr": subprocess.STDOUT,
               "encoding": "utf-8", "errors": "replace"}
    result = subprocess.run([*command, "--system"], **options)
    if result.returncode and "--system" in result.stdout and any(
        message in result.stdout.lower() for message in ("unexpected argument", "unrecognized", "unknown option")
    ):
        result = subprocess.run(command, **options)
    print(result.stdout, end="", flush=True)
    result.check_returncode()


def _clean_runtime(runtime: Path) -> None:
    for executable in (runtime / "Scripts").glob("*.exe"):
        if executable.is_file():
            _verify_child(executable, runtime)
            executable.unlink()
    for entry in (runtime / "Lib/site-packages").glob("*"):
        if entry.name.casefold().startswith(("pytest", "_pytest")):
            if entry.is_dir():
                _remove_tree(entry, runtime)
            else:
                _verify_child(entry, runtime)
                entry.unlink()
    for directory, subdirs, files in os.walk(runtime):
        folder = Path(directory)
        if "__pycache__" in subdirs:
            _remove_tree(folder / "__pycache__", runtime)
            subdirs.remove("__pycache__")
        for name in files:
            if name.lower().endswith((".pyc", ".pyo")):
                bytecode = folder / name
                _verify_child(bytecode, runtime)
                bytecode.unlink()


def _verify_qt_plugins(runtime: Path) -> None:
    plugins = runtime / "Lib/site-packages/PySide6/plugins"
    required = [plugins / "platforms" / name for name in ("qwindows.dll", "qoffscreen.dll")]
    missing = [path for path in required if not path.is_file()]
    for folder in (plugins / "styles", plugins / "imageformats"):
        if not any(path.is_file() for path in folder.glob("*.dll")):
            missing.append(folder / "*.dll")
    if missing:
        raise RuntimeError("Missing Qt runtime plugins:\n" + "\n".join(map(str, missing)))


def compile_launcher(project_root: Path, output_path: Path, icon_path: Path) -> Path:
    """Compile the C# 5 launcher as an x64 Windows GUI executable."""
    csc = _find_tool("csc.exe", _windows_dir() / "Microsoft.NET/Framework64/v4.0.30319/csc.exe")
    output_path = output_path.resolve()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    env = {**os.environ, "TMP": str(output_path.parent), "TEMP": str(output_path.parent)}
    subprocess.run([
        str(csc), "/nologo", "/langversion:5", "/target:winexe", "/platform:x64", "/optimize+",
        "/codepage:65001", "/utf8output", f"/win32icon:{icon_path.resolve()}", "/reference:System.dll",
        f"/out:{output_path}", str(project_root.resolve() / "packaging/LeafDropLauncher.cs"),
    ], cwd=project_root, env=env, check=True)
    return output_path


def _validation_env(validation_dir: Path) -> dict[str, str]:
    windows = _windows_dir()
    profile = str(validation_dir.resolve())
    proxies = ("http_proxy", "https_proxy", "all_proxy")
    env = {key: value for key, value in os.environ.items() if key.casefold() not in (*proxies, "no_proxy")}
    env.update({
        "PATH": os.pathsep.join((str(windows / "System32"), str(windows))),
        "LOCALAPPDATA": profile,
        "USERPROFILE": profile,
        "TMP": profile,
        "TEMP": profile,
        "PYTHONHOME": str(validation_dir / "missing-python"),
        "PYTHONPATH": str(validation_dir / "foreign-modules"),
        "PYTHONSTARTUP": str(validation_dir / "foreign-startup.py"),
        "VIRTUAL_ENV": str(validation_dir / "foreign-venv"),
        "CONDA_PREFIX": str(validation_dir / "foreign-conda"),
        "CONDA_DEFAULT_ENV": "foreign-conda",
        "PYTHONUSERBASE": str(validation_dir / "foreign-userbase"),
    })
    env.update({proxy.upper(): "http://127.0.0.1:9" for proxy in proxies})
    return env


def _validate_launcher(launcher: Path, validation_dir: Path, env: dict[str, str]) -> None:
    result = subprocess.run([str(launcher), "--smoke-test"], cwd=launcher.parent, env=env, timeout=180)
    log = validation_dir / "LeafDropAI/logs/smoke_test.log"
    if result.returncode != 0 or not log.is_file():
        details = log.read_text(encoding="utf-8") if log.is_file() else "The launcher did not write a smoke test log."
        raise RuntimeError(f"Launcher smoke test exited with code {result.returncode}. {log}\n{details}")
    print(f"Launcher smoke test passed. {log}", flush=True)


def build_stage(project_root: Path, run_smoke: bool = True) -> Path:
    """Assemble and validate build/stage before making it available to Inno Setup."""
    project_root = project_root.resolve()
    base_python = _base_python_dir()
    build_dir = project_root / "build"
    stage = build_dir / "stage"
    _verify_child(build_dir, project_root)
    _verify_child(stage, build_dir)
    build_dir.mkdir(exist_ok=True)

    with _packaging_lock(build_dir):
        build_id = uuid4().hex
        candidate = build_dir / f"stage-{build_id}"
        validation_dir = build_dir / "validation" / build_id
        _verify_child(validation_dir, build_dir)
        validation_dir.mkdir(parents=True)
        candidate.mkdir()
        try:
            subprocess.run([sys.executable, "-B", str(project_root / "packaging/generate_icon.py")],
                           cwd=project_root, check=True)
            runtime = candidate / "runtime"
            print(f"Copying standalone Python from {base_python}", flush=True)
            shutil.copytree(base_python, runtime, ignore=_ignore_python_files)
            python = runtime / "python.exe"
            _install_runtime_dependencies(project_root, python)
            _clean_runtime(runtime)
            _verify_qt_plugins(runtime)

            for relative in collect_stage_allowlist(project_root):
                source = project_root / relative
                _verify_child(source, project_root)
                destination = candidate / relative
                destination.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, destination)

            env = _validation_env(validation_dir)
            subprocess.run([
                str(python), "-I", "-B", "-X", "utf8", str(candidate / RUNNER_PATH),
                "--self-check", "--app-dir", str(candidate),
            ], cwd=candidate, env=env, check=True, timeout=120)
            launcher = compile_launcher(project_root, candidate / "LeafDropAI.exe", candidate / ICON_PATH)
            forbidden = (str(Path.home()), str(project_root), str(base_python))
            leaks = scan_hardcoded_host_paths(candidate, forbidden)
            if leaks:
                raise RuntimeError("Build-machine paths found in stage:\n" + "\n".join(leaks))
            if run_smoke:
                _validate_launcher(launcher, validation_dir, env)

            if stage.exists():
                _remove_tree(stage, build_dir)
            candidate.rename(stage)
        finally:
            if candidate.exists():
                _remove_tree(candidate, build_dir)
    return stage


def find_iscc() -> Path:
    """Find the Inno Setup 6 console compiler on the build machine."""
    locations = []
    if local := os.environ.get("LOCALAPPDATA"):
        locations.append(Path(local) / "Programs/Inno Setup 6/ISCC.exe")
    locations.extend(Path(root) / "Inno Setup 6/ISCC.exe" for key in ("ProgramFiles(x86)", "ProgramFiles")
                     if (root := os.environ.get(key)))
    return _find_tool("ISCC.exe", *locations)


def _publish_installer(compiled: Path, installer: Path) -> None:
    checksum = installer.with_suffix(".exe.sha256")
    with compiled.open("rb") as output:
        digest = hashlib.file_digest(output, "sha256").hexdigest()
    pending_checksum = compiled.with_suffix(".exe.sha256")
    pending_checksum.write_text(f"{digest}  {installer.name}\n", encoding="ascii", newline="\n")

    backup = compiled.parent / "previous.sha256"
    if checksum.exists():
        shutil.copy2(checksum, backup)
    pending_checksum.replace(checksum)
    try:
        compiled.replace(installer)
    except OSError:
        if backup.exists():
            backup.replace(checksum)
        else:
            checksum.unlink()
        raise


def compile_installer(project_root: Path) -> Path:
    """Compile the setup EXE and publish it with a SHA-256 checksum."""
    project_root = project_root.resolve()
    iscc = find_iscc()
    build_dir, dist = project_root / "build", project_root / "dist"
    _verify_child(build_dir, project_root)
    _verify_child(dist, project_root)
    dist.mkdir(exist_ok=True)

    installer = dist / INSTALLER_NAME
    with _packaging_lock(build_dir):
        temporary = dist / f"installer-{uuid4().hex}"
        temporary.mkdir()
        try:
            subprocess.run([str(iscc), f"/O{temporary}", str(project_root / "packaging/leafdrop.iss")],
                           cwd=project_root, check=True)
            _publish_installer(temporary / INSTALLER_NAME, installer)
        finally:
            _remove_tree(temporary, dist)
    return installer


def main() -> int:
    """Build the Windows stage and optionally skip the launcher smoke test or Inno Setup."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--skip-iscc", action="store_true", help="Validate the stage without building the installer.")
    parser.add_argument("--skip-smoke", action="store_true", help="Skip the launcher's offscreen smoke test.")
    args = parser.parse_args()
    try:
        stage = build_stage(PROJECT_ROOT, run_smoke=not args.skip_smoke)
        print(f"Stage ready at {stage}", flush=True)
        if not args.skip_iscc:
            print(f"Installer ready at {compile_installer(PROJECT_ROOT)}", flush=True)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"Packaging failed: {error}", file=sys.stderr, flush=True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
