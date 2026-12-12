"""Start the bundled LeafDrop AI desktop application or validate its runtime."""

import argparse
import importlib
import json
import os
from pathlib import Path
import sys


FOREIGN_ENV = (
    "PYTHONHOME", "PYTHONPATH", "PYTHONSTARTUP", "VIRTUAL_ENV", "CONDA_PREFIX",
    "CONDA_DEFAULT_ENV", "PYTHONUSERBASE",
)
SELF_CHECK_MODULES = (
    "cv2", "PIL", "numpy", "scipy", "sklearn", "pandas", "matplotlib",
    "matplotlib.backends.backend_qtagg", "openpyxl", "PySide6.QtWidgets", "PySide6.QtGui",
    "core.contact_angle", "core.formulation_db", "core.optimizer", "core.benchmark",
    "core.camera", "core.report_export", "core.omni_baseline",
    "agent.models", "agent.config_store", "agent.llm_client", "agent.tools",
    "agent.workspace", "agent.orchestrator", "ui.tab_agent", "ui.main_window", "desktop_app",
)


def _prepare_data_dir(data_dir: Path | None, local_app_data: str | None) -> Path:
    if data_dir is None:
        data_dir = Path(local_app_data) / "LeafDropAI" if local_app_data else Path.home() / ".leafdrop_ai"
    data_dir = data_dir.resolve()
    for name in ("logs", "matplotlib", "cache"):
        (data_dir / name).mkdir(parents=True, exist_ok=True)
    return data_dir


def default_data_dir() -> Path:
    """Create and return the per-user directory for logs and caches."""
    return _prepare_data_dir(None, os.environ.get("LOCALAPPDATA"))


def configure_runtime_env(app_dir: Path, data_dir: Path | None = None, env: dict | None = None) -> dict:
    """Configure the running interpreter or return a configured copy of an environment."""
    target = os.environ if env is None else env.copy()
    data_dir = _prepare_data_dir(data_dir, target.get("LOCALAPPDATA"))
    foreign_keys = {key.casefold() for key in FOREIGN_ENV}
    for key in tuple(target):
        if key.casefold() in foreign_keys:
            del target[key]

    bypass_hosts = {}
    for value in (target.get("NO_PROXY", ""), target.get("no_proxy", ""), "127.0.0.1,localhost"):
        for part in value.split(","):
            if host := part.strip():
                bypass_hosts.setdefault(host.casefold(), host)
    bypass = ",".join(bypass_hosts.values())
    settings = {
        "PYTHONUTF8": "1",
        "PYTHONIOENCODING": "utf-8",
        "MPLCONFIGDIR": str(data_dir / "matplotlib"),
        "XDG_CACHE_HOME": str(data_dir / "cache"),
        "QT_ENABLE_HIGHDPI_SCALING": "1",
        "NO_PROXY": bypass,
        "no_proxy": bypass,
    }
    target.update(settings)
    if env is None:
        app_path = str(app_dir.resolve())
        sys.path[:] = [app_path, *(entry for entry in sys.path if entry != app_path)]
    return {**target, **settings}


def run_self_check(app_dir: Path) -> dict:
    """Validate the native runtime, optical pipeline, and built-in field data."""
    configure_runtime_env(app_dir)
    os.environ["QT_QPA_PLATFORM"] = "offscreen"
    for module in SELF_CHECK_MODULES:
        importlib.import_module(module)

    import cv2
    from PySide6.QtGui import QPixmap
    from PySide6.QtWidgets import QApplication, QWidget

    from agent.tools import AgentTools
    from core.benchmark import field_reduction_ledger
    from core.contact_angle import (
        generate_demo_droplet, generate_synthetic_droplet_target, measure_contact_angle, render_annotated_image,
    )
    from core.formulation_db import load_builtin_dataset

    target = generate_synthetic_droplet_target(90.0, tilt_deg=2.0)
    reading = measure_contact_angle(target)
    theta_avg = float(reading["theta_avg"])
    if not abs(theta_avg - 90.0) < 1.0:
        raise RuntimeError(f"The 90° synthetic target measured {theta_avg:.3f}°.")
    tilted = measure_contact_angle(generate_demo_droplet("tilted_auto_level")["image_bgr"])
    if not (abs(tilted["theta_avg"] - 76) < 2 and abs(abs(tilted["orientation_correction_deg"]) - 35) < 2):
        raise RuntimeError("The 35° auto-level target failed.")
    names = {spec["name"] for spec in AgentTools.schemas()}
    readonly = {spec["name"]: spec for spec in AgentTools.schemas(read_only=True)}
    if (len(names) != 21 or len(readonly) != 7 or not names.issuperset(readonly)
            or set(readonly["inspect_calibration"]["parameters"]["properties"]) != {"limit", "offset"}):
        raise RuntimeError("Invalid offline agent tool declarations.")
    encoded, png = cv2.imencode(".png", render_annotated_image(None, reading))
    if not encoded:
        raise RuntimeError("OpenCV could not encode the annotated droplet as PNG.")

    app = QApplication.instance() or QApplication(["LeafDrop AI self-check"])
    platform = app.platformName()
    if platform != "offscreen":
        raise RuntimeError(f"Expected Qt's offscreen platform, got {platform}.")
    widget = QWidget()
    widget.show()
    try:
        app.processEvents()
        pixmap = QPixmap()
        height, width = target.shape[:2]
        if not pixmap.loadFromData(png.tobytes(), "PNG") or (pixmap.width(), pixmap.height()) != (width, height):
            raise RuntimeError(f"Qt could not load the {width} × {height} annotated PNG.")
    finally:
        widget.close()

    dataset, _ = load_builtin_dataset("wheat_wax_nanoemulsion")
    if len(dataset) != 32:
        raise RuntimeError(f"Expected 32 built-in wheat trials, got {len(dataset)}.")
    ledger = field_reduction_ledger(10000, 4, 30.0, 32.0, 64.0, 180.0)
    reduction = ledger["reduction_ratio_pct"]
    if reduction != 50.0:
        raise RuntimeError(f"Expected a 50% field reduction, got {reduction}%.")

    return {
        "ok": True,
        "imports": SELF_CHECK_MODULES,
        "qt_platform": platform,
        "theta_avg": theta_avg,
        "tilted_theta_avg": tilted["theta_avg"],
        "orientation_correction_deg": tilted["orientation_correction_deg"],
        "agent_tools": len(names), "read_only_tools": len(readonly),
        "annotated_png": {"width": width, "height": height},
        "reduction_ratio_pct": reduction,
    }


def main() -> int:
    """Dispatch a runtime self-check, GUI launch, or offscreen smoke test."""
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--self-check", action="store_true", help="Validate the bundled runtime and print JSON.")
    mode.add_argument("--gui", action="store_true", help="Open the desktop application.")
    mode.add_argument("--smoke-test", action="store_true", help="Exercise the real desktop application offscreen.")
    parser.add_argument("--app-dir", type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args()
    if args.self_check:
        print(json.dumps(run_self_check(args.app_dir)))
        return 0

    configure_runtime_env(args.app_dir)
    if args.smoke_test:
        os.environ["QT_QPA_PLATFORM"] = "offscreen"
    from desktop_app import main as desktop_main

    return desktop_main(["--smoke-test"] if args.smoke_test else [])


if __name__ == "__main__":
    raise SystemExit(main())
