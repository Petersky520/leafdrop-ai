"""解析靶标与实体表面对照的双层精度标定。"""

from functools import partial
from math import isfinite
from pathlib import Path

import numpy as np
import pandas as pd
from PySide6.QtCore import QSignalBlocker, Qt, Signal
from PySide6.QtWidgets import (
    QComboBox, QHBoxLayout, QHeaderView, QTableWidget, QTableWidgetItem, QVBoxLayout, QWidget,
)

from core.benchmark import STRATEGY_COLORS
from core.contact_angle import run_benchmark_calibration
from core.report_export import CALIBRATION_LABELS, export_calibration_report_html, export_excel_report
from ui.theme import ACCENT, PRIMARY
from ui.widgets import (
    FIT_METHOD_LABELS, AsyncTaskRunner, DataFrameTable, KpiCard, MplCanvas, button,
    card, label, save_with_dialog, scroll_area,
)


_PHYSICAL_COLUMNS = ("surface", "reference_angle_deg", "leafdrop_angle_deg", "notes")
_PHYSICAL_HEADINGS = ("表面/样品名称", "商用仪器/标准对照角 (°)", "LeafDrop 实测角 (°)", "备注")
_EXAMPLE_PAIRS = (
    ("洁净载玻片", 28.0, 28.7, "亲水表面示例"),
    ("PMMA 标片", 71.0, 70.1, "聚合物表面示例"),
    ("水稻叶对照", 118.0, 118.6, "蜡质叶面示例"),
    ("Parafilm 石蜡膜", 106.0, 105.1, "疏水表面示例"),
    ("PTFE 标片", 115.0, 116.1, "疏水标片示例"),
    ("助剂处理叶", 42.0, 41.6, "润湿铺展示例"),
)


def _physical_angle(value):
    try:
        angle = float(value)
    except ValueError:
        return np.nan
    return angle if isfinite(angle) and 0 <= angle <= 180 else np.nan


def _pair_statistics(pairs):
    summary = dict.fromkeys(("mae_deg", "rmse_deg", "r2", "bias_deg", "loa_lower_deg", "loa_upper_deg"))
    summary["n_pairs"] = len(pairs)
    regression = None
    if len(pairs):
        reference, measured = pairs.T
        differences = measured - reference
        bias = differences.mean()
        summary.update(mae_deg=float(np.mean(np.abs(differences))),
                       rmse_deg=float(np.sqrt(np.mean(differences**2))), bias_deg=float(bias))
        if len(pairs) > 1:
            half_width = 1.96 * differences.std(ddof=1)
            summary.update(loa_lower_deg=float(bias - half_width), loa_upper_deg=float(bias + half_width))
            if np.ptp(reference) > 0:
                slope, intercept = np.polyfit(reference, measured, 1)
                regression = (slope, intercept)
                total = np.sum((measured - measured.mean())**2)
                if total > 0:
                    residual = measured - (reference * slope + intercept)
                    summary["r2"] = float(1 - np.sum(residual**2) / total)
    return summary, regression


def _write_html(path, target, summary, frame):
    report_summary = {key: np.nan if value is None else value for key, value in summary.items()}
    destination = Path(path)
    destination.write_text(export_calibration_report_html(target, report_summary, frame), encoding="utf-8")
    return destination


class CalibrationTab(QWidget):
    """校验标准靶标测角精度，并用可编辑配对数据分析实体一致性。"""

    calibration_updated = Signal(object)
    physical_updated = Signal(object)

    def __init__(self):
        super().__init__()
        self.target_result = None
        self.physical_df = pd.DataFrame(columns=_PHYSICAL_COLUMNS)
        self.physical_summary = {}
        self._export_error = ""
        self.runner = AsyncTaskRunner(self)
        self.runner.succeeded.connect(self._show_target_result)
        self.runner.failed.connect(self._target_failure)
        self.runner.finished.connect(self._after_target)
        self.export_runner = AsyncTaskRunner(self)
        self.export_runner.succeeded.connect(self._report_saved)
        self.export_runner.failed.connect(self._report_failure)
        self.export_runner.finished.connect(self._after_report)

        content = QWidget()
        body = QVBoxLayout(content)
        body.addWidget(self._target_panel())
        body.addWidget(self._physical_panel())
        body.addStretch()
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll_area(content))
        self.restore_physical_examples()

    def _target_panel(self):
        panel, layout = card("第一层 · 软件标准几何靶标")
        actions = QHBoxLayout()
        self.method_combo = QComboBox()
        self.method_combo.setAccessibleName("靶标接触角拟合方法")
        for method, title in FIT_METHOD_LABELS.items():
            self.method_combo.addItem(title, method)
        self.run_target_button = button("运行 15 组多倾角几何靶标标定", self.run_target_calibration, primary=True)
        actions.addWidget(self.method_combo)
        actions.addWidget(self.run_target_button)
        actions.addStretch()
        layout.addLayout(actions)
        self.target_status = label("5 个标准接触角 × 3 个基线倾角。验收要求 MAE < 1.0° 且最大误差 < 2.0°。", "notice")
        layout.addWidget(self.target_status)
        self.target_kpis = {
            "mae_deg": KpiCard("平均绝对误差 MAE"), "rmse_deg": KpiCard("均方根误差 RMSE"),
            "max_error_deg": KpiCard("最大绝对误差"), "passed": KpiCard("标定验收判定"),
        }
        row = QHBoxLayout()
        for kpi in self.target_kpis.values():
            row.addWidget(kpi, 1)
        layout.addLayout(row)
        self.target_canvas = MplCanvas("三种倾角下的接触角测量误差")
        self.target_table = DataFrameTable("15 组多倾角靶标标定逐项误差")
        layout.addWidget(self.target_canvas)
        layout.addWidget(self.target_table)
        self.target_canvas.hide()
        self.target_table.hide()
        return panel

    def _physical_panel(self):
        panel, layout = card("第二层 · 实体表面与商用接触角仪对照")
        layout.addWidget(label(
            "以下预置洁净载玻片、Parafilm 石蜡膜与 PTFE 标片对照示范数据，"
            "支持直接双击表格修改为课题组真实测量读数或增删对比行。", "notice",
        ))
        self.physical_table = QTableWidget(0, len(_PHYSICAL_COLUMNS))
        self.physical_table.setAccessibleName("可编辑的实体表面对照数据")
        self.physical_table.setHorizontalHeaderLabels(_PHYSICAL_HEADINGS)
        self.physical_table.setMinimumHeight(205)
        self.physical_table.setAlternatingRowColors(True)
        self.physical_table.setSelectionBehavior(QTableWidget.SelectionBehavior.SelectRows)
        self.physical_table.setSelectionMode(QTableWidget.SelectionMode.ExtendedSelection)
        self.physical_table.horizontalHeader().setSectionResizeMode(QHeaderView.ResizeMode.Stretch)
        self.physical_table.itemChanged.connect(self.refresh_physical_statistics)
        layout.addWidget(self.physical_table)
        actions = QHBoxLayout()
        for title, callback in (
            ("添加对照行", self.add_physical_row), ("删除选中行", self.delete_physical_rows),
            ("恢复示例对照", self.restore_physical_examples),
        ):
            actions.addWidget(button(title, callback))
        actions.addStretch()
        layout.addLayout(actions)
        self.physical_status = label("", "muted")
        layout.addWidget(self.physical_status)
        self.physical_kpis = {
            "n_pairs": KpiCard("配对测量数"), "mae_deg": KpiCard("MAE"),
            "rmse_deg": KpiCard("RMSE"), "r2": KpiCard("回归 R²"),
            "bias_deg": KpiCard("Bias / 一致性界限"),
        }
        indicators = QHBoxLayout()
        for kpi in self.physical_kpis.values():
            indicators.addWidget(kpi, 1)
        layout.addLayout(indicators)
        self.physical_canvas = MplCanvas("线性一致性回归与 Bland–Altman 分析", min_height=310)
        layout.addWidget(self.physical_canvas)
        exports = QHBoxLayout()
        self.html_button = button("导出标定验证报告 (HTML)", lambda: save_with_dialog(
            self, "导出标定验证报告", "LeafDrop_标定报告.html", "HTML (*.html)",
            partial(self.export_html_to_path, wait=False),
        ))
        exports.addWidget(self.html_button)
        exports.addWidget(button("导出标定数据 (Excel)", lambda: save_with_dialog(
            self, "导出标定数据", "LeafDrop_标定数据.xlsx", "Excel (*.xlsx)", self.export_excel_to_path,
        )))
        exports.addStretch()
        layout.addLayout(exports)
        self.export_status = label("", "muted")
        layout.addWidget(self.export_status)
        return panel

    def run_target_calibration(self):
        """后台测量五个标准角与三个基线倾角的笛卡尔组合。"""
        if self.runner.busy:
            return False
        method = self.method_combo.currentData()
        self.target_status.setText(f"正在运行 15 组几何靶标 · {FIT_METHOD_LABELS[method]}…")
        self.run_target_button.setEnabled(False)
        self.method_combo.setEnabled(False)
        return self.runner.start(partial(
            run_benchmark_calibration, angles=(30, 60, 90, 120, 150), tilts=(0.0, 3.0, -3.0), method=method,
        ))

    def _after_target(self):
        self.run_target_button.setEnabled(True)
        self.method_combo.setEnabled(True)

    def _target_failure(self, message):
        self.target_status.setText(f"靶标标定未完成 · {message}")

    def apply_calibration(self, result):
        self.method_combo.setCurrentIndex(self.method_combo.findData(result["fit_method"]))
        self._show_target_result(result)

    def _show_target_result(self, result):
        self.target_result = dict(result, fit_method=self.method_combo.currentData())
        for key in ("mae_deg", "rmse_deg", "max_error_deg"):
            self.target_kpis[key].set_value(f"{result[key]:.3f}°")
        self.target_kpis["passed"].set_value("PASS (<1.0°)" if result["passed"] else "需复核")
        self.target_status.setText(
            f"已完成 {len(result['records_df'])} 组 · {self.method_combo.currentText()} · "
            "验收阈值 MAE < 1.0°，最大绝对误差 < 2.0°"
        )
        self.target_table.set_frame(result["records_df"], labels=CALIBRATION_LABELS)
        self.target_canvas.clear_and_draw(lambda figure: self._draw_target(figure, result["records_df"]))
        self.target_table.show()
        self.target_canvas.show()
        self.calibration_updated.emit(self.target_result)

    @staticmethod
    def _draw_target(figure, records):
        axis = figure.add_subplot()
        axis.axhspan(-2, 2, color=PRIMARY, alpha=.08, label="允许误差 ±2°")
        axis.axhline(0, color="#718581", linewidth=1)
        for (tilt, rows), color in zip(records.groupby("tilt_deg"), STRATEGY_COLORS):
            axis.plot(rows["true_angle_deg"], rows["error_deg"], "o-", color=color, label=f"基线倾角 {tilt:+g}°")
        axis.set(xlabel="标准靶标接触角 (°)", ylabel="实测角 − 标准角 (°)")
        axis.grid(alpha=.18)
        axis.legend(frameon=False)

    def restore_physical_examples(self):
        """恢复六条明确标注为示例的实体对照记录。"""
        self.set_physical_pairs([dict(zip(_PHYSICAL_COLUMNS, values)) for values in _EXAMPLE_PAIRS])

    def set_physical_pairs(self, pairs):
        """一次更新全部配对，完成后再刷新统计。"""
        table = self.physical_table
        with QSignalBlocker(table):
            table.setRowCount(len(pairs))
            for row, pair in enumerate(pairs):
                values = [pair.get(key, "") for key in _PHYSICAL_COLUMNS]
                for column, value in enumerate(values):
                    item = QTableWidgetItem(str(value))
                    if column in (1, 2):
                        item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                    table.setItem(row, column, item)
        self.refresh_physical_statistics()

    def add_physical_row(self):
        """新增一条空白对照，并将输入焦点移到样品名称。"""
        table = self.physical_table
        row = table.rowCount()
        with QSignalBlocker(table):
            table.insertRow(row)
            for column in range(len(_PHYSICAL_COLUMNS)):
                table.setItem(row, column, QTableWidgetItem(""))
        table.setCurrentCell(row, 0)
        table.editItem(table.item(row, 0))
        self.refresh_physical_statistics()

    def delete_physical_rows(self):
        """删除所有选定的实体对照行。"""
        table = self.physical_table
        rows = sorted({index.row() for index in table.selectionModel().selectedRows()}, reverse=True)
        with QSignalBlocker(table):
            for row in rows:
                table.removeRow(row)
        self.refresh_physical_statistics()

    def refresh_physical_statistics(self):
        """重算有效配对的偏差、回归及 Bland–Altman 一致性界限。"""
        table = self.physical_table
        records = []
        for row in range(table.rowCount()):
            name, reference, measured, notes = [
                item.text().strip() if (item := table.item(row, column)) else ""
                for column in range(table.columnCount())
            ]
            records.append((name, _physical_angle(reference), _physical_angle(measured), notes))
        self.physical_df = pd.DataFrame(records, columns=_PHYSICAL_COLUMNS)
        pairs = self.physical_df[["reference_angle_deg", "leafdrop_angle_deg"]].dropna().to_numpy(dtype=float)
        summary, regression = _pair_statistics(pairs)
        self.physical_summary = summary
        for key, kpi in self.physical_kpis.items():
            value = summary[key]
            if value is None:
                rendered = "—"
            elif key == "n_pairs":
                rendered = str(value)
            elif key == "r2":
                rendered = f"{value:.4f}"
            else:
                rendered = f"{value:+.2f}°" if key == "bias_deg" else f"{value:.2f}°"
            kpi.set_value(rendered)
        lower, upper = summary["loa_lower_deg"], summary["loa_upper_deg"]
        self.physical_kpis["bias_deg"].set_detail(
            f"95% 一致性界限 {lower:+.2f}° 至 {upper:+.2f}°" if lower is not None else "",
        )
        excluded = table.rowCount() - summary["n_pairs"]
        self.physical_status.setText(
            f"{summary['n_pairs']} 组有效配对。空白或角度不在 0°–180° 的行计入待补录（{excluded} 行）。"
        )
        self.physical_canvas.clear_and_draw(lambda figure: self._draw_physical(figure, pairs, summary, regression))
        self.physical_updated.emit(self.physical_df)

    @staticmethod
    def _draw_physical(figure, pairs, summary, regression):
        agreement, bland = figure.subplots(1, 2)
        agreement.set(title="实体对照线性一致性", xlabel="对照角 (°)", ylabel="LeafDrop 实测角 (°)")
        bland.set(title="Bland–Altman 差值分析", xlabel="配对角均值 (°)", ylabel="实测角 − 对照角 (°)")
        for axis in (agreement, bland):
            axis.grid(alpha=.18)
            axis.set_axisbelow(True)
        if not len(pairs):
            for axis in (agreement, bland):
                axis.text(.5, .5, "等待有效配对", transform=axis.transAxes, ha="center")
            return
        reference, measured = pairs.T
        bounds = np.array([pairs.min() - 2, pairs.max() + 2])
        agreement.scatter(reference, measured, color=PRIMARY, label="配对读数")
        agreement.plot(bounds, bounds, "--", color="#64748B", label="一致线 y = x")
        agreement.set(xlim=bounds, ylim=bounds, aspect="equal")
        if regression is not None:
            slope, intercept = regression
            domain = np.array([reference.min(), reference.max()])
            agreement.plot(domain, slope * domain + intercept, color=ACCENT,
                           label=f"回归 y = {slope:.3f}x {intercept:+.2f}")
        agreement.legend(frameon=False, fontsize=9)
        bland.scatter(pairs.mean(axis=1), measured - reference, color=PRIMARY)
        bland.axhline(summary["bias_deg"], color=PRIMARY, label=f"平均差 {summary['bias_deg']:+.2f}°")
        if summary["loa_lower_deg"] is not None:
            bland.axhline(summary["loa_lower_deg"], color=ACCENT, linestyle="--", label="一致性界限 ±1.96σ")
            bland.axhline(summary["loa_upper_deg"], color=ACCENT, linestyle="--")
        bland.legend(frameon=False, fontsize=9)

    def export_html_to_path(self, path, *, wait=True):
        """后台渲染 300 DPI 报告配图并写入独立的标定 HTML。"""
        task = partial(_write_html, path, self.target_result, self.physical_summary, self.physical_df)
        if not self.export_runner.start(task):
            raise ValueError("标定报告正在生成，请等待当前任务完成。")
        self._export_error = ""
        self.html_button.setEnabled(False)
        self.export_status.setText("正在生成标定验证报告…")
        if wait:
            if not self.export_runner.wait_all(60000):
                raise ValueError("标定报告仍在生成，请查看导出状态。")
            if self._export_error:
                raise ValueError(self._export_error)
        return Path(path)

    def _report_saved(self, path):
        self.export_status.setText(f"已导出 {path.name}。")

    def _report_failure(self, message):
        self._export_error = message
        self.export_status.setText(f"标定报告导出未完成 · {message}")

    def _after_report(self):
        self.html_button.setEnabled(True)

    def export_excel_to_path(self, path):
        """把当前靶标数据及实体配对记录写入 Excel。"""
        target = self.target_result["records_df"] if self.target_result is not None else None
        destination = Path(path)
        destination.write_bytes(export_excel_report(calibration_df=target, physical_cal_df=self.physical_df))
        return destination
