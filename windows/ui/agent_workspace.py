"""把助手的同步工作区协议映射到 Qt 所属线程。"""

from concurrent.futures import CancelledError, Future
from dataclasses import replace
from functools import partial
from pathlib import Path

from PySide6.QtCore import QObject, QThread, Qt, Signal, Slot
from PySide6.QtWidgets import QFileDialog

from agent.workspace import WorkspaceState
from core.camera import IMAGE_EXTENSIONS, load_image_bgr
from core.contact_angle import measure_contact_angle
from core.formulation_db import load_user_dataset, safe_csv_cell
from core.report_export import export_excel_report
from ui.tab_vision import _video


_IMPORTS = {
    "IMAGE": "液滴图像 (" + " ".join("*" + ext for ext in sorted(IMAGE_EXTENSIONS)) + ")",
    "VIDEO": "铺展视频 (*.mp4 *.avi *.mov *.mkv)",
    "CSV": "配方数据 (*.csv)",
    "XLSX": "配方数据 (*.xlsx)",
}
_EXPORTS = {
    "ANNOTATED_PNG": "拟合标注.png", "WETTING_HTML": "润湿报告.html",
    "DATA_XLSX": "配方数据.xlsx", "COMPREHENSIVE_XLSX": "综合汇总.xlsx",
    "CALIBRATION_CSV": "实体标定.csv", "AGENT_MARKDOWN": "实验纪要.md",
}


class DesktopAgentWorkspacePort(QObject):
    """快照按变更失效。工作线程等待一次主线程槽调用，不持有业务锁。"""

    _requested = Signal(object, object)

    def __init__(self, window):
        super().__init__(window)
        self.window = window
        self._state = None
        self._requested.connect(self._dispatch, Qt.ConnectionType.BlockingQueuedConnection)
        for signal in (
            window.vision_tab.measurement_updated, window.vision_tab.sequence_updated,
            window.vision_tab.settings_changed, window.optimizer_tab.optimization_updated,
            window.optimizer_tab.surface_updated, window.calibration_tab.calibration_updated,
            window.calibration_tab.physical_updated, window.benchmark_tab.analysis_updated,
            window.adjuvant_tab.recommendations_updated,
        ):
            signal.connect(self.invalidate)

    @Slot()
    def invalidate(self):
        self._state = None

    @Slot(object, object)
    def _dispatch(self, operation, reply):
        try:
            self._check_active()
            reply.set_result(operation())
        except Exception as error:
            reply.set_exception(error)

    def _call(self, operation, *args):
        if QThread.currentThread() == self.thread():
            self._check_active()
            return operation(*args)
        reply = Future()
        self._requested.emit(partial(operation, *args), reply)
        return reply.result()

    def _check_active(self):
        if self.window._closing:
            raise CancelledError("窗口正在关闭。")
        token = self.window.agent_tab.token
        if token:
            token.check()

    def snapshot(self) -> WorkspaceState:
        return self._call(self._snapshot)

    def spray_report(self):
        def current():
            tab = self.window.vision_tab.spray
            if not tab.available or tab.runner.busy or not tab.report:
                raise ValueError('请先在拍测页选择照片并等待完成。')
            return tab.report
        return self._call(current)

    def _snapshot(self):
        if self._state is None:
            window = self.window
            vision, optimizer = window.vision_tab, window.optimizer_tab
            calibration, benchmark = window.calibration_tab, window.benchmark_tab
            pairs = calibration.physical_df.dropna(subset=["reference_angle_deg", "leafdrop_angle_deg"])
            self._state = WorkspaceState(
                active_case=window.dataset_meta["key"], datasets=window.datasets.copy(),
                custom_cases=frozenset(window.custom_cases), measurement=vision.last_measurement,
                sequence=vision.last_sequence, fit_settings=vision._parameters(),
                physical_pairs=tuple(pairs.to_dict("records")), calibration=calibration.target_result,
                optimizer=optimizer.workspace_result(), model=optimizer.last_run.optimizer if optimizer.last_run else None,
                surface=optimizer.surface_result, backtest=benchmark.benchmark_result,
                ledger=benchmark.workspace_ledger, adjuvants=window.adjuvant_tab.analysis,
            )
        return self._state

    def _check_expected(self, expected):
        self._check_active()
        if self._snapshot() is not expected:
            raise ValueError("工作区已变化，请重新确认。")

    def commit(self, expected, **changes):
        self._call(self._commit, expected, changes)

    def _commit(self, expected, changes):
        self._check_expected(expected)
        state = replace(expected, **changes)
        window = self.window
        vision, optimizer = window.vision_tab, window.optimizer_tab
        calibration, benchmark = window.calibration_tab, window.benchmark_tab
        if (("measurement" in changes and vision.runner.busy)
                or ("calibration" in changes and calibration.runner.busy)
                or (changes.get("optimizer") and optimizer.runner.busy)
                or (changes.get("surface") and optimizer.surface_runner.busy)
                or (changes.get("backtest") and benchmark.runner.busy)):
            raise ValueError("对应页面正在计算，请稍后重试。")
        if "physical_pairs" in changes and len(expected.physical_pairs) != len(calibration.physical_df):
            raise ValueError("请先补全或删除标定页的未完成行。")
        if state.active_case not in state.datasets:
            raise ValueError("未知配方案例。")

        if {"datasets", "custom_cases", "active_case"} & changes.keys():
            window.datasets = state.datasets.copy()
            window.custom_cases = set(state.custom_cases)
            if state.active_case != expected.active_case or state.dataset is not expected.dataset:
                window.display_case(state.active_case)
        if "measurement" in changes:
            vision.load_measurement_input(demo=window.agent_tab.confirmed_demo, measurement=state.measurement,
                                          sequence=state.sequence,
                                          fit_settings={"camera_pitch_deg": None, **state.fit_settings})
        elif "fit_settings" in changes:
            vision.apply_fit_settings(state.fit_settings)
        if "physical_pairs" in changes:
            calibration.set_physical_pairs(state.physical_pairs)
        if "calibration" in changes:
            calibration.apply_calibration(state.calibration)
        if "adjuvants" in changes:
            window.adjuvant_tab.apply_adjuvants(state.adjuvants)
        if changes.get("optimizer"):
            optimizer.apply_optimization(state.optimizer, state.model)
        if changes.get("surface"):
            optimizer.apply_surface(state.surface)
        if changes.get("backtest"):
            benchmark.apply_backtest(state.backtest)
        if changes.get("ledger"):
            benchmark.apply_ledger(state.ledger)
        self.invalidate()

    def _choose_input(self, expected, kind):
        self._check_expected(expected)
        path, _ = QFileDialog.getOpenFileName(self.window, "选择导入文件", "", _IMPORTS[kind])
        if path:
            self._check_expected(expected)
        return path

    def import_file(self, expected, kind, case_key):
        if kind not in _IMPORTS or case_key != expected.active_case:
            raise ValueError("导入类型或目标案例无效。")
        path = self._call(self._choose_input, expected, kind)
        if not path:
            return False
        # 只在本地解码用户所选文件。路径和解析器异常均不进入工具结果。
        try:
            if kind in ("CSV", "XLSX"):
                if Path(path).suffix.lower() != "." + kind.lower():
                    raise ValueError
                dataset = load_user_dataset(Path(path), case_key)
                changes = dict(datasets={**expected.datasets, case_key: dataset},
                               custom_cases=expected.custom_cases | {case_key},
                               optimizer=None, model=None, surface=None, backtest=None, ledger=None)
            elif kind == "IMAGE":
                result = measure_contact_angle(load_image_bgr(path), **expected.fit_settings)
                changes = dict(measurement=result, sequence=None)
            else:
                reading = _video(path, expected.fit_settings)
                if reading.measurement is None:
                    raise ValueError
                changes = dict(measurement=reading.measurement, sequence=reading.sequence)
        except Exception:
            raise ValueError("导入失败，请检查所选文件格式、内容和当前案例。") from None
        self.commit(expected, **changes)
        return True

    def save_export(self, expected, kind):
        if kind not in _EXPORTS:
            raise ValueError("未知导出类型。")
        return self._call(self._save_export, expected, kind)

    def _save_calibration_csv(self, path):
        frame = self.window.calibration_tab.physical_df.copy()
        for name in ("surface", "notes"):
            frame[name] = frame[name].map(safe_csv_cell)
        frame.to_csv(path, index=False, encoding="utf-8-sig")

    def _save_export(self, expected, kind):
        self._check_expected(expected)
        window = self.window
        name = _EXPORTS[kind]
        suffix = Path(name).suffix
        path, _ = QFileDialog.getSaveFileName(window, "另存为", "LeafDrop_" + name, f"{name} (*{suffix})")
        if not path:
            return False
        self._check_expected(expected)
        destination = Path(path)
        if not destination.suffix:
            destination = destination.with_suffix(suffix)
        if destination.suffix.lower() != suffix:
            raise ValueError("文件扩展名与所选导出格式不符。")
        exports = {
            "ANNOTATED_PNG": window.vision_tab.export_annotated_to_path,
            "WETTING_HTML": window.vision_tab.export_html_to_path,
            "DATA_XLSX": lambda p: p.write_bytes(export_excel_report(history_df=expected.dataset[0])),
            "COMPREHENSIVE_XLSX": window.benchmark_tab.export_summary_to_path,
            "CALIBRATION_CSV": self._save_calibration_csv,
            "AGENT_MARKDOWN": window.agent_tab.export_to_path,
        }
        try:
            exports[kind](destination)
        except Exception:
            raise ValueError("导出失败，请检查数据和所选位置的写入权限。") from None
        return True
