"""多目标制剂优化、Pareto 前沿、三维响应面及推荐导出。"""

from dataclasses import dataclass
from functools import partial
from pathlib import Path

import numpy as np
import pandas as pd
from matplotlib.ticker import PercentFormatter
from PySide6.QtCore import QSignalBlocker, Qt, Signal
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QFormLayout, QHBoxLayout, QListWidget, QListWidgetItem,
    QSpinBox, QTabWidget, QVBoxLayout, QWidget,
)

from core.formulation_db import get_adjuvant, is_high_risk_adjuvant
from core.optimizer import MultiObjectiveBayesianOptimizer, recommendations_to_frame
from core.report_export import export_excel_report
from ui.theme import ACCENT, PRIMARY
from ui.widgets import (
    AsyncTaskRunner, Collapsible, DataFrameTable, MplCanvas, adjuvant_label, button,
    card, label, save_with_dialog, scroll_area,
)


@dataclass(frozen=True, eq=False)
class OptimizationRun:
    """一次寻优的原始配方表、模型、Pareto 掩码和推荐结果。"""

    history: pd.DataFrame
    meta: dict
    optimizer: MultiObjectiveBayesianOptimizer
    result: dict
    recommendations: pd.DataFrame

    @property
    def objectives(self):
        """返回这次寻优的预测目标。"""
        return self.optimizer.objective_cols

    @property
    def pareto_mask(self):
        """返回与历史试验逐行对齐的原始掩码。"""
        return self.result["pareto_mask"]


def _suggest(history, meta, objectives, acquisition, batch_size, allowed):
    model = MultiObjectiveBayesianOptimizer(
        meta["feature_specs"], objectives, [meta["objective_directions"][key] for key in objectives],
        acquisition=acquisition,
    )
    result = model.suggest(history, batch_size, allowed_choices={meta["categorical_col"]: allowed})
    return OptimizationRun(history, meta, model, result, recommendations_to_frame(result["recommendations"]))


def _set_choices(combo, choices, titles):
    selected = combo.currentData()
    with QSignalBlocker(combo):
        combo.clear()
        for value in choices:
            combo.addItem(titles[value], value)
        if (index := combo.findData(selected)) >= 0:
            combo.setCurrentIndex(index)


class OptimizerTab(QWidget):
    """按当前配方模式设置约束并运行多目标贝叶斯优化。"""

    optimization_updated = Signal(object)
    surface_updated = Signal()

    def __init__(self):
        super().__init__()
        self.history = self.meta = self.last_run = None
        self._closing = False
        self._surface_job = self.surface_result = None
        self._pending_surface = False
        self.runner = AsyncTaskRunner(self)
        self.runner.succeeded.connect(self._show_result)
        self.runner.failed.connect(self._show_error)
        self.runner.finished.connect(self._after_run)
        self.surface_runner = AsyncTaskRunner(self)
        self.surface_runner.succeeded.connect(self._show_surface)
        self.surface_runner.failed.connect(self._surface_failure)
        self.surface_runner.finished.connect(self._after_surface)

        content = QWidget()
        body = QVBoxLayout(content)
        body.addWidget(self._configuration_panel())
        self.status = label("请选择配方数据。", "notice")
        self.error_label = label("", "error")
        self.error_label.hide()
        body.addWidget(self.status)
        body.addWidget(self.error_label)
        body.addWidget(self._results_panel())
        self.history_table = DataFrameTable("已加载的历史配方试验", min_height=200)
        self.history_panel = Collapsible("历史配方试验", self.history_table)
        body.addWidget(self.history_panel)
        body.addStretch()
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll_area(content))

    def _configuration_panel(self):
        self.controls, layout = card("多目标贝叶斯优化")
        self.dataset_title = label("", "muted")
        layout.addWidget(self.dataset_title)
        self.goal_layout = QHBoxLayout()
        self.goal_boxes = {}
        layout.addLayout(self.goal_layout)

        form = QFormLayout()
        self.acquisition = QComboBox()
        self.acquisition.addItem("EHVI-MC", "ehvi_mc")
        self.acquisition.addItem("ParEGO", "parego")
        self.batch_size = QSpinBox()
        self.batch_size.setRange(1, 5)
        self.batch_size.setValue(3)
        form.addRow("采集函数", self.acquisition)
        form.addRow("批推荐数", self.batch_size)
        layout.addLayout(form)

        self.exclude_high_risk = QCheckBox("自动禁选高生态风险对照助剂（如 NP-10 / OP-10）")
        self.exclude_high_risk.setChecked(True)
        self.allow_silicone = QCheckBox("允许聚醚改性三硅氧烷等有机硅助剂")
        self.allow_silicone.setChecked(True)
        layout.addWidget(self.exclude_high_risk)
        layout.addWidget(self.allow_silicone)
        self.banned_materials = QListWidget()
        self.banned_materials.setAccessibleName("手动禁用的助剂或壁材")
        self.banned_materials.setMaximumHeight(132)
        layout.addWidget(Collapsible("手动禁用助剂或壁材", self.banned_materials))
        self.run_button = button("运行多目标贝叶斯优化", self.run_optimization, primary=True)
        self.run_button.setEnabled(False)
        layout.addWidget(self.run_button, alignment=Qt.AlignmentFlag.AlignLeft)

        self.acquisition.currentIndexChanged.connect(self._configuration_changed)
        self.batch_size.valueChanged.connect(self._configuration_changed)
        self.exclude_high_risk.toggled.connect(self._configuration_changed)
        self.allow_silicone.toggled.connect(self._configuration_changed)
        self.banned_materials.itemChanged.connect(self._configuration_changed)
        return self.controls

    def _results_panel(self):
        self.results, layout = card("下一轮推荐配方")
        self.charts = QTabWidget()
        self.pareto_canvas = MplCanvas("历史 Pareto 前沿与推荐点预测不确定性")
        self.charts.addTab(self.pareto_canvas, "Pareto 前沿")
        surface_page = QWidget()
        surface_layout = QVBoxLayout(surface_page)
        controls = QHBoxLayout()
        self.surface_x, self.surface_y = QComboBox(), QComboBox()
        for name, control in (("X 轴因子", self.surface_x), ("Y 轴因子", self.surface_y)):
            caption = label(name, wrap=False)
            caption.setBuddy(control)
            controls.addWidget(caption)
            controls.addWidget(control, 1)
        controls.addWidget(button("更新响应面", self._request_surface))
        surface_layout.addLayout(controls)
        self.surface_note = label("其余因子固定为首条推荐的参数。拖动鼠标可旋转。", "muted")
        surface_layout.addWidget(self.surface_note)
        self.surface_canvas = MplCanvas("可旋转的三维预测响应面", min_height=330)
        surface_layout.addWidget(self.surface_canvas)
        self.charts.addTab(surface_page, "3D 预测响应面")
        self.importance_canvas = MplCanvas("置换特征重要性")
        self.charts.addTab(self.importance_canvas, "置换特征重要性")
        form = QFormLayout()
        self.surface_target = QComboBox()
        form.addRow("响应面与特征重要性目标", self.surface_target)
        layout.addLayout(form)
        layout.addWidget(self.charts)
        self.recommendation_table = DataFrameTable("下一轮配方与预测均值、标准差", min_height=172)
        layout.addWidget(self.recommendation_table)
        actions = QHBoxLayout()
        actions.addWidget(button("导出推荐 CSV", lambda: save_with_dialog(
            self, "导出推荐 CSV", "LeafDrop_推荐.csv", "CSV (*.csv)", self.export_csv_to_path,
        )))
        actions.addWidget(button("导出推荐 Excel", lambda: save_with_dialog(
            self, "导出推荐 Excel", "LeafDrop_推荐.xlsx", "Excel (*.xlsx)", self.export_excel_to_path,
        )))
        actions.addStretch()
        layout.addLayout(actions)
        self.surface_x.currentIndexChanged.connect(self._surface_x_changed)
        self.surface_y.currentIndexChanged.connect(self._request_surface)
        self.surface_target.currentIndexChanged.connect(self._target_changed)
        self.results.hide()
        return self.results

    def set_dataset(self, frame, meta):
        """按新配方表配置目标与材料，并失效旧结果。"""
        same_case = self.meta is not None and self.meta["key"] == meta["key"]
        previous = {key: box.isChecked() for key, box in self.goal_boxes.items()} if same_case else {}
        banned = self._banned_choices() if same_case else set()
        self.history, self.meta = frame, meta
        self.dataset_title.setText(f"{meta['name']} · {len(frame)} 组试验")
        while self.goal_layout.count():
            layout_item = self.goal_layout.takeAt(0)
            if widget := layout_item.widget():
                widget.deleteLater()
        self.goal_boxes = {}
        for key in meta["objective_cols"]:
            direction = "最大化" if meta["objective_directions"][key] else "最小化"
            check = QCheckBox(f"{direction}{meta['field_labels'][key]}")
            required = key == "contact_angle_deg"
            check.setChecked(required or previous.get(key, key == meta["primary_retention_col"]))
            check.setEnabled(not required)
            check.toggled.connect(self._configuration_changed)
            self.goal_boxes[key] = check
            self.goal_layout.addWidget(check)
        self.goal_layout.addStretch()
        material = meta["categorical_col"]
        choices = next(spec["choices"] for spec in meta["feature_specs"] if spec["name"] == material)
        with QSignalBlocker(self.banned_materials):
            self.banned_materials.clear()
            for key in choices:
                item = QListWidgetItem(adjuvant_label(key), self.banned_materials)
                item.setData(Qt.ItemDataRole.UserRole, key)
                item.setCheckState(Qt.CheckState.Checked if key in banned else Qt.CheckState.Unchecked)
        self.history_table.set_frame(frame, labels=meta["field_labels"], formatters={material: adjuvant_label})
        self._configuration_changed()
        self._after_run()

    def _banned_choices(self):
        return {
            item.data(Qt.ItemDataRole.UserRole) for index in range(self.banned_materials.count())
            if (item := self.banned_materials.item(index)).checkState() == Qt.CheckState.Checked
        }

    def _configuration_changed(self):
        self.results.hide()
        self.surface_result = None
        self.error_label.hide()
        self.recommendation_table.set_frame(pd.DataFrame())
        if self.last_run is not None:
            self.last_run = None
            self.optimization_updated.emit(None)
        if self.history is None or len(self.history) < 2:
            self.status.setText("寻优需要至少两组历史配方试验。")
        elif self.runner.busy:
            self.status.setText("正在完成先前数据的寻优…")
        else:
            self.status.setText("选择两个或三个目标后运行寻优。")

    def run_optimization(self):
        """启动核心寻优引擎，按选择限制新配方的材料。"""
        if self.runner.busy or self._closing or self.history is None:
            return False
        objectives = [key for key, check in self.goal_boxes.items() if check.isChecked()]
        if "contact_angle_deg" not in objectives or len(objectives) < 2:
            self._show_error("请保留接触角，并选择滞留量 / 包封率或生态成本指数。")
            return False
        banned = self._banned_choices()
        exclude_high_risk = self.exclude_high_risk.isChecked()
        allow_silicone = self.allow_silicone.isChecked()
        allowed = []
        for index in range(self.banned_materials.count()):
            key = self.banned_materials.item(index).data(Qt.ItemDataRole.UserRole)
            if key in banned or (exclude_high_risk and is_high_risk_adjuvant(key)):
                continue
            if allow_silicone or key != "trisiloxane_silwet":
                allowed.append(key)
        if not allowed:
            self._show_error("当前约束排除了所有材料，请调整禁用选项。")
            return False
        self._configuration_changed()
        self.status.setText("正在拟合高斯过程并评估候选配方…")
        self.controls.setEnabled(False)
        return self.runner.start(partial(
            _suggest, self.history, self.meta, objectives, self.acquisition.currentData(),
            self.batch_size.value(), allowed,
        ))

    def _after_run(self):
        self.controls.setEnabled(not self.runner.busy and not self._closing)
        self.run_button.setEnabled(self.history is not None and len(self.history) >= 2)

    def _show_error(self, message):
        self.status.setText("未能完成配方寻优。")
        self.error_label.setText(message)
        self.error_label.show()

    def workspace_result(self):
        """只向工具公开可序列化的参数、推荐和 Pareto 试验编号。"""
        run = self.last_run
        if run is None:
            return None
        result = dict(run.result)
        mask = result.pop("pareto_mask")
        result.update(targets=run.objectives, acquisition=run.optimizer.acquisition,
                      pareto_run_ids=run.history.run_id[mask].tolist())
        result.setdefault("options", dict(auto_exclude_high_risk=self.exclude_high_risk.isChecked(),
                                          allow_silicone=self.allow_silicone.isChecked(),
                                          manual_excluded=sorted(self._banned_choices())))
        return result

    def apply_optimization(self, result, model):
        options = result["options"]
        for key, box in self.goal_boxes.items():
            box.setChecked(key in result["targets"])
        self.acquisition.setCurrentIndex(self.acquisition.findData(result["acquisition"]))
        self.batch_size.setValue(len(result["recommendations"]))
        self.exclude_high_risk.setChecked(options["auto_exclude_high_risk"])
        self.allow_silicone.setChecked(options["allow_silicone"])
        excluded = {(get_adjuvant(k) or {}).get("key", k) for k in options["manual_excluded"]}
        with QSignalBlocker(self.banned_materials):
            for i in range(self.banned_materials.count()):
                item = self.banned_materials.item(i)
                key = item.data(Qt.ItemDataRole.UserRole)
                banned = key in excluded or (get_adjuvant(key) or {}).get("category") in excluded
                item.setCheckState(Qt.CheckState.Checked if banned else Qt.CheckState.Unchecked)
        mask = self.history.run_id.isin(result["pareto_run_ids"]).to_numpy()
        run = OptimizationRun(self.history, self.meta, model, dict(result, pareto_mask=mask),
                              recommendations_to_frame(result["recommendations"]))
        self._show_result(run, auto_surface=False)

    def _show_result(self, run, *, auto_surface=True):
        if run.history is not self.history:
            self.status.setText("当前配方数据已更新，请重新运行寻优。")
            return
        self.last_run = run
        projection = " · 三目标前沿在接触角–滞留率平面上的投影" if len(run.objectives) == 3 else ""
        if self.meta["primary_retention_col"] not in run.objectives:
            projection = " · 滞留指标用于历史投影，推荐点的预测见表格"
        self.status.setText(
            f"历史 Pareto 试验 {run.pareto_mask.sum()} / {len(run.history)} · "
            f"支配超体积 {run.result['hypervolume']:.3f}{projection}"
        )
        field_labels = run.meta["field_labels"]
        labels = {**field_labels, "acq_score": "采集分", "improves_pareto": "Pareto 改善概率"}
        for target in run.objectives:
            labels[f"pred_mean_{target}"] = f"{field_labels[target]} · 均值"
            labels[f"pred_std_{target}"] = f"{field_labels[target]} · 标准差"
        material = run.meta["categorical_col"]
        self.recommendation_table.set_frame(run.recommendations, labels=labels, formatters={material: adjuvant_label})
        self.pareto_canvas.clear_and_draw(lambda figure: self._draw_pareto(figure, run))
        _set_choices(self.surface_target, run.objectives, field_labels)
        _set_choices(self.surface_x, self._continuous_features(), field_labels)
        self.surface_result = None
        self.surface_canvas.hide()
        self.surface_note.setText("选择坐标轴和预测目标，点击更新响应面。")
        self._set_surface_y()
        if auto_surface:
            self._request_surface()
        self._draw_importance()
        self.results.show()
        self.optimization_updated.emit(run)

    @staticmethod
    def _draw_pareto(figure, run):
        axis = figure.add_subplot()
        x, y = "contact_angle_deg", run.meta["primary_retention_col"]
        axis.scatter(run.history[x], run.history[y], color="#698B88", alpha=.55, s=28, label="历史试验")
        front = run.history.loc[run.pareto_mask]
        axis.scatter(front[x], front[y], color=PRIMARY, s=49, label="历史 Pareto 前沿")
        recommendations = run.recommendations
        if y in run.objectives:
            axis.errorbar(
                recommendations[f"pred_mean_{x}"], recommendations[f"pred_mean_{y}"],
                xerr=recommendations[f"pred_std_{x}"], yerr=recommendations[f"pred_std_{y}"],
                fmt="D", capsize=4, color=ACCENT, label="AI 推荐（均值 ± 1σ）",
            )
        labels = run.meta["field_labels"]
        axis.set(xlabel=f"{labels[x]} ↓", ylabel=f"{labels[y]} ↑")
        axis.grid(alpha=.18)
        axis.legend(frameon=False)

    def _continuous_features(self):
        if self.last_run is None:
            return []
        return [name for name, (low, high) in self.last_run.optimizer.space.continuous.items() if high > low]

    def _surface_x_changed(self):
        if self.last_run is None:
            return
        self._set_surface_y()
        self._request_surface()

    def _set_surface_y(self):
        x = self.surface_x.currentData()
        _set_choices(self.surface_y, [key for key in self._continuous_features() if key != x],
                     self.last_run.meta["field_labels"])

    def _target_changed(self):
        if self.last_run is not None:
            self._request_surface()
            self._draw_importance()

    def _request_surface(self):
        run = self.last_run
        if run is None or self._closing:
            return
        x, y, target = (combo.currentData() for combo in (self.surface_x, self.surface_y, self.surface_target))
        if not all((x, y, target)):
            self.surface_canvas.hide()
            self.surface_note.setText("响应面需要至少两个取值变化的连续因子。")
            return
        if self.surface_runner.busy:
            self._pending_surface = True
            return
        self._surface_job = (run, x, y, target)
        first = run.result["recommendations"][0]
        fixed = {name: first[name] for name in run.optimizer.space.specs}
        self.surface_note.setText("正在计算响应面…")
        self.surface_runner.start(partial(run.optimizer.predict_surface, x, y, fixed, target))

    def _show_surface(self, values):
        run, x, y, target = self._surface_job
        if self._closing or run is not self.last_run or self._pending_surface:
            return
        points = np.column_stack([v.ravel() for v in values]).tolist()
        z = values[2]
        self.surface_result = dict(x=x, y=y, target=target, points=points, grid_size=len(z),
                                   minimum=points[z.argmin()], maximum=points[z.argmax()])
        self._draw_surface(values, "其余因子固定为首条推荐的参数。拖动鼠标可旋转。")

    def apply_surface(self, result):
        size = result["grid_size"]
        values = np.asarray(result["points"]).T.reshape(3, size, size)
        for combo, key in ((self.surface_x, "x"), (self.surface_y, "y"), (self.surface_target, "target")):
            with QSignalBlocker(combo):
                combo.setCurrentIndex(combo.findData(result[key]))
            if key == "x":
                self._set_surface_y()
        self.surface_result = result
        self._draw_surface(values, "其余因子固定为训练集的中位数或众数。拖动鼠标可旋转。")
        self._draw_importance()
        self.charts.setCurrentIndex(1)

    def _draw_surface(self, values, note):
        labels = self.meta["field_labels"]
        x, y, target = (self.surface_result[k] for k in ("x", "y", "target"))

        def draw(figure):
            axis = figure.add_subplot(projection="3d")
            surface = axis.plot_surface(*values, cmap="GnBu", linewidth=0)
            axis.set(xlabel=labels[x], ylabel=labels[y], zlabel=labels[target])
            figure.colorbar(surface, ax=axis, shrink=.65, pad=.15)

        self.surface_canvas.clear_and_draw(draw)
        self.surface_canvas.show()
        self.surface_note.setText(note)
        self.surface_updated.emit()

    def _surface_failure(self, message):
        if self._surface_job[0] is self.last_run:
            self.surface_note.setText(message)

    def _after_surface(self):
        if self._pending_surface:
            self._pending_surface = False
            self._request_surface()

    def _draw_importance(self):
        run = self.last_run
        target = self.surface_target.currentData()
        weights = sorted(run.result["feature_importance"][target].items(), key=lambda entry: entry[1])

        def draw(figure):
            axis = figure.add_subplot()
            axis.barh([run.meta["field_labels"][key] for key, _ in weights],
                      [weight for _, weight in weights], color=PRIMARY)
            axis.set(xlabel="置换特征重要性（归一化权重）", xlim=(0, 1))
            axis.xaxis.set_major_formatter(PercentFormatter(xmax=1))
            axis.grid(axis="x", alpha=.18)
            axis.set_axisbelow(True)

        self.importance_canvas.clear_and_draw(draw)

    def _require_run(self):
        if self.last_run is None:
            raise ValueError("请先运行多目标贝叶斯优化。")
        return self.last_run

    def export_csv_to_path(self, path):
        """导出保留机器可读列名的 UTF-8 CSV。"""
        self._require_run().recommendations.to_csv(path, index=False, encoding="utf-8-sig")
        return Path(path)

    def export_excel_to_path(self, path):
        """导出推荐点及同源历史试验工作表。"""
        run = self._require_run()
        destination = Path(path)
        destination.write_bytes(export_excel_report(recommendations_df=run.recommendations, history_df=run.history))
        return destination

    def prepare_close(self):
        """允许现有线程完成，停止提交后续的响应面计算。"""
        self._closing = True
        self._pending_surface = False
