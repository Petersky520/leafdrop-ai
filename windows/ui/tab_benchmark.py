"""四策略回测、田间减施账本与同源科研报告。"""

from functools import partial
from io import BytesIO
from math import isfinite
from pathlib import Path

import pandas as pd
from PIL import Image, PngImagePlugin
from PySide6.QtCore import QSignalBlocker, Qt, Signal
from PySide6.QtWidgets import (
    QFileDialog, QFormLayout, QGridLayout, QHBoxLayout, QMessageBox, QSpinBox, QVBoxLayout, QWidget,
)

from core.benchmark import STRATEGIES, STRATEGY_COLORS, field_reduction_ledger, run_benchmark
from core.formulation_db import BUILTIN_CASES, adjuvant_dataframe, load_builtin_dataset
from core.report_export import LEDGER_LABELS, SUMMARY_LABELS, export_excel_report, generate_publication_figures
from ui.theme import ACCENT
from ui.widgets import (
    AsyncTaskRunner, Collapsible, DataFrameTable, DropPreviewCard, KpiCard, MplCanvas,
    adjuvant_label, button, card, compact_combo, decimal_input, label, ledger_frame, save_with_dialog, scroll_area,
)


PARETO_PROJECTION = "三目标 Pareto 前沿在接触角–滞留率平面上的投影"
FIGURE_TITLES = {
    "droplet_fitting.png": "液滴剪影与接触角拟合",
    "calibration_error.png": "解析靶标标定误差",
    "pareto_front.png": "Pareto 前沿与下一轮配方建议",
    "benchmark_convergence.png": "四策略收敛曲线",
}


def _publication_images(revision, sources):
    images = generate_publication_figures(**sources)
    if subtitle := sources.get("pareto_subtitle"):
        # The same title is drawn by Stage 1. Preserve it in PNG metadata for archive search.
        metadata = PngImagePlugin.PngInfo()
        metadata.add_itxt("Title", f"{FIGURE_TITLES['pareto_front.png']}\n{subtitle}")
        with Image.open(BytesIO(images["pareto_front.png"])) as image, BytesIO() as output:
            image.save(output, format="PNG", dpi=image.info["dpi"], pnginfo=metadata)
            images["pareto_front.png"] = output.getvalue()
    return revision, sources, images


class BenchmarkTab(QWidget):
    """连接回测、减施测算和由其他模块供数的原生科研导出。"""

    analysis_updated = Signal()
    case_requested = Signal(str)

    def __init__(self):
        super().__init__()
        self.history = self.meta = None
        self.dataset_frame = self.dataset_meta = None
        self.benchmark_result = self.benchmark_history = None
        self.vision_result = self.vision_sequence = None
        self.optimization = self.calibration_result = self.physical_calibration = None
        self.ledger_result = None
        self.generated_figures, self.figure_inputs = {}, {}
        self._figure_revision = 0
        self.runner = AsyncTaskRunner(self)
        self.runner.succeeded.connect(self._show_benchmark)
        self.runner.failed.connect(self._benchmark_failure)
        self.runner.finished.connect(self._sync_actions)
        self.figure_runner = AsyncTaskRunner(self)
        self.figure_runner.succeeded.connect(self._show_figures)
        self.figure_runner.failed.connect(self.figure_failure)
        self.figure_runner.finished.connect(self._sync_actions)

        content = QWidget()
        body = QVBoxLayout(content)
        body.addWidget(self._benchmark_panel())
        body.addWidget(self._ledger_panel())
        body.addWidget(self._publication_panel())
        body.addStretch()
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll_area(content))
        self._load_pool()

    def _benchmark_panel(self):
        panel, layout = card("四策略无泄露回测")
        self.case_combo = compact_combo()
        for key, meta in BUILTIN_CASES.items():
            self.case_combo.addItem(meta["title"], key)
        self.n_init, self.n_budget, self.n_seeds = QSpinBox(), QSpinBox(), QSpinBox()
        self.n_init.setRange(2, 32)
        self.n_budget.setRange(2, 32)
        self.n_seeds.setRange(1, 30)
        self.n_init.setValue(4)
        self.n_budget.setValue(16)
        self.n_seeds.setValue(8)
        grid = QGridLayout()
        grid.addWidget(label("回测案例", wrap=False), 0, 0)
        grid.addWidget(self.case_combo, 0, 1, 1, 5)
        for index, (title, control) in enumerate((
            ("共同初始试验数", self.n_init), ("累计试验预算", self.n_budget), ("随机种子数", self.n_seeds),
        )):
            grid.addWidget(label(title, wrap=False), 1, index * 2)
            grid.addWidget(control, 1, index * 2 + 1)
        layout.addLayout(grid)
        self.run_button = button("运行四策略回测", self.run_benchmark, primary=True)
        layout.addWidget(self.run_button, alignment=Qt.AlignmentFlag.AlignLeft)
        self.status = label("", "notice")
        layout.addWidget(self.status)
        self.benchmark_canvas = MplCanvas("支配超体积与最低接触角的四策略回测收敛曲线", min_height=318)
        self.summary_table = DataFrameTable("四策略回测结果汇总")
        self.benchmark_kpis = {
            "experiment_reduction_pct": KpiCard("节省试验次数", detail="LeafDrop MOBO 相对随机筛选"),
            "angle_reduction_pct": KpiCard("接触角降幅", detail="预算终点，MOBO 相对随机筛选"),
            "hypervolume_gain_pct": KpiCard("超体积提升", detail="预算终点，MOBO 相对随机筛选"),
        }
        kpis = QHBoxLayout()
        for kpi in self.benchmark_kpis.values():
            kpis.addWidget(kpi, 1)
        layout.addLayout(kpis)
        layout.addWidget(self.benchmark_canvas)
        layout.addWidget(self.summary_table)
        self.benchmark_canvas.hide()
        self.summary_table.hide()
        self.case_combo.currentIndexChanged.connect(self._request_case)
        self.n_init.valueChanged.connect(self.n_budget.setMinimum)
        return panel

    def _ledger_panel(self):
        panel, layout = card("田间农药减施增效生态经济账本")
        self.baseline_run, self.optimized_run = compact_combo(), compact_combo()
        comparisons = QFormLayout()
        comparisons.addRow("基准试验", self.baseline_run)
        comparisons.addRow("优化试验", self.optimized_run)
        layout.addLayout(comparisons)
        self.area_mu = decimal_input(10000, minimum=.01, decimals=2, step=100)
        self.sprays_per_year = QSpinBox()
        self.sprays_per_year.setRange(0, 10000)
        self.sprays_per_year.setValue(4)
        self.baseline_ai_g_per_mu = decimal_input(30.0, decimals=2)
        self.baseline_retention_pct = decimal_input(32.0, minimum=.01, maximum=100, decimals=2)
        self.optimized_retention_pct = decimal_input(64.0, minimum=.01, maximum=100, decimals=2)
        self.ai_price_cny_per_kg = decimal_input(180.0, decimals=2)
        self.baseline_adj_cost = decimal_input(2.5, decimals=2, step=.1)
        self.optimized_adj_cost = decimal_input(3.2, decimals=2, step=.1)
        self._ledger_inputs = {
            "area_mu": self.area_mu, "sprays_per_year": self.sprays_per_year,
            "baseline_ai_g_per_mu": self.baseline_ai_g_per_mu, "baseline_retention_pct": self.baseline_retention_pct,
            "optimized_retention_pct": self.optimized_retention_pct, "ai_price_cny_per_kg": self.ai_price_cny_per_kg,
            "baseline_adjuvant_cost_per_mu": self.baseline_adj_cost,
            "optimized_adjuvant_cost_per_mu": self.optimized_adj_cost,
        }
        form_columns = QHBoxLayout()
        forms = (QFormLayout(), QFormLayout())
        for index, (key, control) in enumerate(self._ledger_inputs.items()):
            forms[index // 4].addRow(LEDGER_LABELS[key], control)
            control.valueChanged.connect(self.update_ledger)
        for form in forms:
            form_columns.addLayout(form, 1)
        layout.addLayout(form_columns)
        self.ledger_kpis = {
            "reduction_ratio_pct": KpiCard("等效减施比例"),
            "total_annual_net_savings_wan": KpiCard("总年净收益 (万元)"),
            "annual_env_loss_reduction_kg_per_10k_mu": KpiCard("万亩年环境减排 (kg)"),
        }
        indicators = QHBoxLayout()
        for kpi in self.ledger_kpis.values():
            indicators.addWidget(kpi, 1)
        layout.addLayout(indicators)
        self.ledger_note = label("", "notice")
        layout.addWidget(self.ledger_note)
        self.ledger_table = DataFrameTable("等效减施账本明细", min_height=205)
        layout.addWidget(Collapsible("查看账本明细", self.ledger_table))
        self.baseline_run.currentIndexChanged.connect(lambda: self._ledger_selection_changed(
            self.baseline_run, self.baseline_retention_pct,
        ))
        self.optimized_run.currentIndexChanged.connect(lambda: self._ledger_selection_changed(
            self.optimized_run, self.optimized_retention_pct,
        ))
        return panel

    def _publication_panel(self):
        panel, layout = card("300 DPI 科研配图与综合报告")
        self.source_note, self.publication_status = label("", "notice"), label("", "muted")
        layout.addWidget(self.source_note)
        layout.addWidget(self.publication_status)
        actions = QHBoxLayout()
        self.figures_button = button("生成 300 DPI 科研配图", self.generate_figures, primary=True)
        self.save_figures_button = button("保存全部科研配图 (PNG)", self._choose_figure_folder)
        self.summary_button = button("导出综合 Excel 汇总", lambda: save_with_dialog(
            self, "导出综合报告", "LeafDrop_综合汇总.xlsx", "Excel (*.xlsx)", self.export_summary_to_path,
        ))
        for control in (self.figures_button, self.save_figures_button, self.summary_button):
            actions.addWidget(control)
        actions.addStretch()
        layout.addLayout(actions)
        self.figure_previews = {}
        preview_group = QWidget()
        preview_layout = QGridLayout(preview_group)
        preview_layout.setContentsMargins(0, 0, 0, 0)
        for index, (filename, title) in enumerate(FIGURE_TITLES.items()):
            preview = DropPreviewCard(title, min_height=190)
            preview.hide()
            preview_layout.addWidget(preview, index // 2, index % 2)
            self.figure_previews[filename] = preview
        layout.addWidget(preview_group)
        return panel

    def set_dataset(self, frame, meta):
        """在选中当前案例时使用主窗口的最新配方表作为回测池。"""
        self.dataset_frame, self.dataset_meta = frame, meta
        with QSignalBlocker(self.case_combo):
            self.case_combo.setCurrentIndex(self.case_combo.findData(meta["key"]))
        self._load_pool()

    def _request_case(self):
        if self.dataset_meta is None:
            self._load_pool()
        else:
            self.case_requested.emit(self.case_combo.currentData())

    def _load_pool(self):
        case = self.case_combo.currentData()
        reset_rates = (self.meta is None or self.meta["key"] != case
                       or "field_retention_pct" in self.history)
        if reset_rates:
            # 演示情景与实测值分开，切换案例或移除实测列后不沿用旧表的读数。
            for control, default in ((self.baseline_retention_pct, 32), (self.optimized_retention_pct, 64)):
                with QSignalBlocker(control):
                    control.setValue(default)
        if self.dataset_meta is not None and self.dataset_meta["key"] == case:
            self.history, self.meta = self.dataset_frame, self.dataset_meta
        else:
            self.history, self.meta = load_builtin_dataset(case)
        size = len(self.history)
        self.n_init.setMaximum(max(2, size))
        self.n_budget.setRange(self.n_init.value(), max(2, size))
        self.benchmark_result = self.benchmark_history = None
        self._load_ledger_runs()
        self.benchmark_canvas.hide()
        self.summary_table.hide()
        self.summary_table.set_frame(pd.DataFrame())
        for kpi in self.benchmark_kpis.values():
            kpi.set_value("—")
        self.status.setText(f"{size} 组候选试验 · {self.meta['data_disclaimer']}")
        self._sources_changed()

    def _load_ledger_runs(self):
        primary, category = self.meta["primary_retention_col"], self.meta["categorical_col"]
        values = self.history[primary]
        positions = (
            (values - values.median()).abs().to_numpy().argmin(),
            values.to_numpy().argmax(),
        )
        field = "field_retention_pct"
        rates = (pd.to_numeric(self.history[field], errors="coerce") if field in self.history
                 else pd.Series(float("nan"), index=self.history.index))
        valid = [i for i, value in enumerate(rates) if pd.notna(value) and 0 < value <= 100]
        if valid:
            ordered = sorted(valid, key=lambda i: rates.iloc[i])
            positions = (ordered[0], ordered[-1])
        captions = []
        for i, row in enumerate(self.history.to_dict("records")):
            rate = f" · 田间 {rates.iloc[i]:g}%" if pd.notna(rates.iloc[i]) else ""
            captions.append(f"#{row['run_id']} · {adjuvant_label(row[category])} · {row[primary]:.3g}{rate}")
        selectors = (
            (self.baseline_run, self.baseline_retention_pct), (self.optimized_run, self.optimized_retention_pct),
        )
        for (combo, control), position in zip(selectors, positions):
            with QSignalBlocker(combo):
                combo.clear()
                for index, caption in enumerate(captions):
                    combo.addItem(caption, index)
                combo.setCurrentIndex(int(position))
            self._prefill_retention(combo, control)
        self.update_ledger()

    def _prefill_retention(self, combo, control):
        column = "field_retention_pct"
        if column in self.history:
            value = pd.to_numeric(self.history.iloc[combo.currentData()][column], errors="coerce")
            if pd.notna(value) and isfinite(value) and 0 < value <= 100:
                with QSignalBlocker(control):
                    control.setValue(value)

    def _ledger_selection_changed(self, combo, control):
        self._prefill_retention(combo, control)
        self.update_ledger()

    def update_ledger(self):
        """用当前田间情景输入实时更新核心减施账本。"""
        inputs = {key: control.value() for key, control in self._ledger_inputs.items()}
        self._show_ledger(field_reduction_ledger(**inputs))

    def _show_ledger(self, ledger):
        self.ledger_result = {key: value for key, value in ledger.items()
                              if key not in ("inputs", "baseline_run_id", "optimized_run_id")}
        self.workspace_ledger = ledger
        for key, kpi in self.ledger_kpis.items():
            unit = "%" if key == "reduction_ratio_pct" else ""
            kpi.set_value(f"{ledger[key]:,.2f}{unit}")
        primary = self.meta["field_labels"][self.meta["primary_retention_col"]]
        self.ledger_note.setText(
            f"{ledger['assumptions']}\n"
            f"试验按{primary}比较。田间滞留率采用手动输入，或载入实验表的 field_retention_pct 列预填。"
        )
        self.ledger_table.set_frame(ledger_frame(self.ledger_result))
        self.analysis_updated.emit()

    def apply_ledger(self, ledger):
        """同步助手实际采用的场景、试验编号及单价。"""
        for combo, field in ((self.baseline_run, "baseline_run_id"), (self.optimized_run, "optimized_run_id")):
            run_id = ledger.get(field)
            matches = self.history.run_id.tolist()
            with QSignalBlocker(combo):
                combo.setCurrentIndex(matches.index(run_id) if run_id in matches else -1)
        for key, control in self._ledger_inputs.items():
            with QSignalBlocker(control):
                control.setValue(ledger[key])
        self._show_ledger(ledger)

    def apply_backtest(self, result):
        self.n_init.setValue(result["n_init"])
        self.n_budget.setValue(result["n_budget"])
        self.n_seeds.setValue(result["n_seeds"])
        self._show_benchmark((self.history, result))

    def run_benchmark(self):
        """启动不读取候选目标的四策略回测。"""
        if self.runner.busy or len(self.history) < 2:
            return False
        history, meta = self.history, self.meta
        budget = (self.n_init.value(), self.n_budget.value(), self.n_seeds.value())

        def run():
            result = run_benchmark(
                history, meta["feature_specs"], meta["objective_cols"], meta["maximize"], *budget,
                retention_col=meta["primary_retention_col"],
            )
            return history, result

        self.status.setText("正在运行共同初始点的四策略序贯回测…")
        started = self.runner.start(run)
        self._sync_actions()
        return started

    def _benchmark_failure(self, message):
        self.status.setText(f"回测未完成 · {message}")

    def _show_benchmark(self, output):
        history, result = output
        if history is not self.history:
            return
        self.benchmark_history, self.benchmark_result = history, result
        self.status.setText(
            f"回测完成 · {result['n_seeds']} 个种子 · {result['n_init']} 组共同初始试验"
            f" · 预算 {result['n_budget']} 组"
        )
        for key, kpi in self.benchmark_kpis.items():
            value = result["summary"][STRATEGIES[0]][key]
            kpi.set_value("—" if value is None else f"{value:+.1f}%")
        summary = pd.DataFrame.from_dict(result["summary"], orient="index").rename_axis("策略").reset_index()
        self.summary_table.set_frame(summary, labels=SUMMARY_LABELS)
        self.benchmark_canvas.clear_and_draw(lambda figure: self._draw_convergence(figure, result))
        self.benchmark_canvas.show()
        self.summary_table.show()
        self._sources_changed()
        self.analysis_updated.emit()

    @staticmethod
    def _draw_convergence(figure, result):
        axes = figure.subplots(1, 2, sharex=True)
        for axis, metric, title in zip(axes, ("hv", "min_angle"), ("支配超体积", "最低接触角 (°)")):
            for strategy, color in zip(STRATEGIES, STRATEGY_COLORS):
                curve = result["curves"][strategy]
                x, mean, spread = (curve[key].to_numpy() for key in ("step", f"{metric}_mean", f"{metric}_std"))
                axis.plot(x, mean, ".-", color=color, label=strategy)
                axis.fill_between(x, mean - spread, mean + spread, alpha=.15, color=color)
            axis.set(title=title, ylabel=title, xlabel="累计试验次数")
            axis.grid(alpha=.18)
        axes[0].axhline(result["target_hypervolume"], color=ACCENT, linestyle="--", label="90% 超体积达标线")
        axes[0].legend(frameon=False, fontsize=8)
        figure.suptitle("四策略回测（均值 ± 1σ）")

    def set_vision_result(self, result):
        """接收视觉测量的原始结果，以核心引擎渲染液滴拟合图。"""
        self.vision_result = result
        self._sources_changed()

    def set_vision_sequence(self, sequence):
        """接收用于综合台账的视觉时间序列。"""
        self.vision_sequence = sequence

    def set_optimization(self, run):
        """接收寻优所使用的历史表、原始 Pareto 掩码和推荐。"""
        self.optimization = run
        self._sources_changed()

    def set_calibration_result(self, result):
        """接收几何靶标标定结果。"""
        self.calibration_result = result
        self._sources_changed()

    def set_physical_calibration(self, frame):
        """接收综合汇总报告所用的实体对照表。"""
        self.physical_calibration = frame

    def _sources_changed(self):
        self._figure_revision += 1
        self.generated_figures, self.figure_inputs = {}, {}
        for preview in self.figure_previews.values():
            preview.set_image(None)
            preview.hide()
        present = [
            title for title, data in (
                ("液滴实测", self.vision_result), ("几何靶标标定", self.calibration_result),
                ("Pareto 寻优", self.optimization), ("四策略回测", self.benchmark_result),
            ) if data is not None
        ]
        self.source_note.setText("可用图源 · " + "、".join(present) if present else "完成任一测量或分析即可出图。")
        self.publication_status.clear()
        self._sync_actions()

    def _sync_actions(self):
        self.run_button.setEnabled(not self.runner.busy and len(self.history) >= 2)
        has_sources = any(value is not None for value in (
            self.vision_result, self.calibration_result, self.optimization, self.benchmark_result,
        ))
        self.figures_button.setEnabled(has_sources and not self.figure_runner.busy)
        self.save_figures_button.setEnabled(bool(self.generated_figures) and not self.figure_runner.busy)

    def generate_figures(self):
        """异步导出当前同源结果的 300 DPI PNG。"""
        if not self.figures_button.isEnabled():
            return False
        sources = {
            "vision_result": self.vision_result, "calibration_result": self.calibration_result,
            "benchmark_result": self.benchmark_result,
        }
        if run := self.optimization:
            sources.update(
                history_df=run.history, pareto_mask=run.pareto_mask, recommendations_df=run.recommendations,
                y_col=run.meta["primary_retention_col"],
                pareto_subtitle=PARETO_PROJECTION if len(run.objectives) == 3 and "eco_cost_index" in run.objectives else None,
            )
        self.publication_status.setText("正在生成原始 300 DPI PNG…")
        started = self.figure_runner.start(partial(_publication_images, self._figure_revision, sources))
        self._sync_actions()
        return started

    def _show_figures(self, output):
        revision, sources, images = output
        if revision != self._figure_revision:
            self.publication_status.setText("图源已更新，可重新生成配图。")
            return
        self.figure_inputs, self.generated_figures = sources, images
        for filename, data in images.items():
            preview = self.figure_previews[filename]
            preview.set_image(data)
            preview.show()
        self.publication_status.setText(f"已生成 {len(images)} 张 300 DPI 科研配图。")

    def figure_failure(self, message):
        """在科研配图面板显示绘图或文件错误。"""
        self.publication_status.setText(f"科研配图操作未完成 · {message}")

    def _choose_figure_folder(self):
        if folder := QFileDialog.getExistingDirectory(self, "选择保存科研配图的目录"):
            conflicts = [filename for filename in self.generated_figures if (Path(folder) / filename).exists()]
            if conflicts:
                choice = QMessageBox.question(self, "覆盖已有配图", "覆盖以下文件？\n" + "\n".join(conflicts))
                if choice != QMessageBox.StandardButton.Yes:
                    return
            try:
                self.save_figures_to_folder(folder)
            except (OSError, ValueError) as error:
                self.figure_failure(str(error))

    def save_figures_to_folder(self, folder):
        """批量保存原始 PNG 字节，保留 300 DPI 和可检索的图题。"""
        if not self.generated_figures:
            raise ValueError("请先生成科研配图。")
        destination = Path(folder)
        paths = []
        for filename, data in self.generated_figures.items():
            path = destination / filename
            path.write_bytes(data)
            paths.append(path)
        self.publication_status.setText(f"已保存 {len(paths)} 张 PNG 至 {destination}。")
        return paths

    def export_summary_to_path(self, path):
        """导出所有当前可用来源的多工作表 Excel 报告。"""
        vision = None
        if self.vision_sequence is not None:
            vision = self.vision_sequence["frames"]
        elif self.vision_result is not None:
            vision = pd.DataFrame([{key: value for key, value in self.vision_result.items()
                                    if isinstance(value, (str, int, float))}])
        if vision is not None and "perspective_mode" in vision:
            vision = vision.copy()
            columns = [c for c in vision if c.startswith("theta") or c == "spreading_factor"]
            vision.loc[vision.perspective_mode == "TOP_DOWN_FALLBACK", columns] = float("nan")
        run = self.optimization
        target = self.calibration_result["records_df"] if self.calibration_result is not None else None
        history = self.dataset_frame if self.dataset_frame is not None else self.history
        destination = Path(path)
        destination.write_bytes(export_excel_report(
            vision_df=vision, calibration_df=target, physical_cal_df=self.physical_calibration,
            recommendations_df=run.recommendations if run is not None else None,
            history_df=run.history if run is not None else history, benchmark_result=self.benchmark_result,
            ledger_result=self.ledger_result, adjuvants_df=adjuvant_dataframe(),
            benchmark_history_df=self.benchmark_history,
        ))
        return destination
