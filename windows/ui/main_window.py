"""LeafDrop AI 主窗口、配方数据和跨模块结果同步。"""

from math import ceil
from pathlib import Path
from time import monotonic

import pandas as pd
from PySide6.QtCore import QCoreApplication, QSignalBlocker, QTimer, Qt
from PySide6.QtGui import QAction, QIcon, QKeySequence
from PySide6.QtWidgets import (
    QDialog, QDialogButtonBox, QFileDialog, QFrame, QHBoxLayout,
    QMainWindow, QMessageBox, QPlainTextEdit, QTabWidget, QVBoxLayout, QWidget,
)

from core.formulation_db import BUILTIN_CASES, generate_excel_template, load_builtin_dataset, load_user_dataset
from ui.agent_workspace import DesktopAgentWorkspacePort
from ui.tab_adjuvant import AdjuvantTab
from ui.tab_agent import AgentTab
from ui.tab_benchmark import BenchmarkTab
from ui.tab_calibration import CalibrationTab
from ui.tab_optimizer import OptimizerTab
from ui.tab_vision import VisionTab
from ui.theme import APP_QSS, prepare_qt_fonts
from ui.widgets import button, card, compact_combo, label, save_with_dialog


_SUBTITLE = "绿色农药减施增效处方 AI 优化与便携式手机视觉叶面接触角快测平台"
_TABS = ("拍测", "配方寻优", "助剂筛选", "回测与出图", "双层标定", "AI 助手")
_CASE_LABELS = {
    "wheat_wax_nanoemulsion": "小麦蜡质叶 · 纳米乳 ME",
    "apple_leaf_microcapsule": "苹果/甘蓝叶 · 微囊 CS",
    "botanical_ew_formulation": "植物源制剂 · 水乳剂 EW",
}
_FORMULAS = """接触角与动态润湿
360° 全方向识别叶面基线并自动扶正，手机在画面内旋转的角度与相机俯角不同。
平视时直接测角。俯角 α 在 4°–32° 时按球冠透视关系 cos β = cos θ cos α，
从表观角 β 反演真实角 θ。超过 32° 或仅见顶视轮廓时只参考铺展尺寸，不写回接触角。
在叶面剪影上拟合基线 y = ax + b，倾角 φ = arctan(a)。以基线中心 p 为支点，
令 p′ = R(−φ)(pᵢ − p) + p，对像素作仿射校正后提取亚像素边缘。
Taubin 圆拟合用归一化代数残差估计圆心 (x_c, y_c) 与半径 R，θ = arccos((y_c − y_b)/R)。
椭圆法在轮廓与校正基线的交点上求切线。局部法在左右接触点邻域拟合多项式后求导。
θ/2 高宽法用 θ = 2 arctan(2h/w)。平均角为 (θL + θR)/2，左右差为 |θL − θR|。
球冠估算 V = πh[3(w/2)² + h²]/6，铺展因子 β = w/(6V/π)^(1/3)。
动态拟合 θ(t) = θ∞ + (θ₀ − θ∞)e^(−kt)。序列达到 30 s 时优先使用实测插值。

多目标贝叶斯寻优
高斯过程估计每个目标的预测均值 μ(x) 与标准差 σ(x)。调转最大化目标符号并缩放，
用 Pareto 支配关系计算前沿及其相对参考点的支配超体积 HV。
EHVI-MC 以蒙特卡洛样本近似 E[HV(P ∪ {Y(x)}) − HV(P)]。
ParEGO 随机选择目标权重 w，对最小化目标 z 拟合 maxᵢ(wᵢzᵢ) + 0.05 Σᵢ wᵢzᵢ，再最大化期望改善。
四策略共用初始点。仅在选点完成后使用全池目标，按可达超体积的 90% 评估进度。

田间减施的有效沉积守恒
D = A₀r₀ = A₁r₁，因此 A₁ = A₀r₀/r₁，而减施比例为 1 − r₀/r₁。
年减量为 (A₀ − A₁) × 喷施次数 × 面积。年净收益为省药成本减去年度新增助剂成本。
相同有效沉积条件下，减施量等于未滞留量的减少。

双层标定
配对差 d = LeafDrop 实测角 − 对照角，Bias = mean(d)。
MAE = mean(|d|)，RMSE = √mean(d²)，一致性界限为 Bias ± 1.96 × sd(d)。"""
_HARDWARE = """手机或现有 USB 摄像头可复用。以下为便携装置的预算示例，合计 50–150 元。

手机夹、小三脚架或可调滑轨 · 15–35 元
可夹式微距镜头 · 10–30 元
USB LED 背光板、磨砂扩散片 · 10–25 元
微量移液器或微量进样针、吸头 · 10–45 元
载玻片、叶片夹和简易水平尺 · 5–15 元

滴液与拍摄 SOP
拍摄口诀 · 平视优先，斜拍俯角 4°–32°，勿从正上方拍。锁焦背光，落滴起连续拍摄至少 30 秒。
1. 调平底座，固定平整、完整的叶片。让相机光轴与叶面平行，背光经扩散片均匀照亮剪影。
2. 锁定焦距和曝光，让叶面基线横贯画面，液滴及两侧接触点清晰可见。
3. 对照和处理组固定使用同一滴液体积（如 5 µL）。靠近叶面缓慢落滴，每次换洁净吸头并更换测点。
4. 静态比较使用相同的滴后读数时刻。动态实验从液滴接触叶面开始记录至少 30 秒。
5. 先运行标准靶标并做实体表面对照，复核左右角差和四种方法的读数。记录滴液体积、
   滴后时间、温湿度、作物部位与重复次数，保留原图和标注报告。"""


class LeafDropMainWindow(QMainWindow):
    """原生主界面，负责统一数据源、六模块联动与安全退出。"""

    def __init__(self, *, load_demo=True, config_store=None):
        super().__init__()
        prepare_qt_fonts()
        self.setWindowTitle("LeafDrop AI")
        self.resize(1320, 880)
        self.setMinimumSize(1000, 660)
        self.setStyleSheet(APP_QSS)
        icon = Path(__file__).resolve().parents[1] / "packaging" / "assets" / "leafdrop.ico"
        if icon.is_file():
            self.setWindowIcon(QIcon(str(icon)))

        self.datasets: dict[str, tuple[pd.DataFrame, dict]] = {k: load_builtin_dataset(k) for k in BUILTIN_CASES}
        self.custom_cases: set[str] = set()
        self.dataset_df = self.dataset_meta = None
        self._closing = False
        self.vision_tab = VisionTab(autoload=False)
        self.optimizer_tab = OptimizerTab()
        self.adjuvant_tab = AdjuvantTab()
        self.benchmark_tab = BenchmarkTab()
        self.calibration_tab = CalibrationTab()
        self.workspace = DesktopAgentWorkspacePort(self)
        self.agent_tab = AgentTab(self.workspace, config_store)
        self.vision_tab.spray.ask.connect(self.ask_spray)
        self.tabs = QTabWidget()
        for title, tab in zip(_TABS, (
            self.vision_tab, self.optimizer_tab, self.adjuvant_tab, self.benchmark_tab, self.calibration_tab,
            self.agent_tab,
        )):
            self.tabs.addTab(tab, title)

        root = QWidget()
        layout = QVBoxLayout(root)
        layout.setContentsMargins(14, 12, 14, 10)
        layout.setSpacing(10)
        layout.addWidget(self._brand_banner())
        modules = QHBoxLayout()
        modules.setSpacing(10)
        modules.addWidget(self._dataset_panel())
        modules.addWidget(self.tabs, 1)
        layout.addLayout(modules, 1)
        self.setCentralWidget(root)
        self._create_menus()

        self.benchmark_tab.case_requested.connect(self.display_case)
        self.vision_tab.sample_appended.connect(self._on_sample_appended)
        self.vision_tab.measurement_updated.connect(self.benchmark_tab.set_vision_result)
        self.vision_tab.sequence_updated.connect(self.benchmark_tab.set_vision_sequence)
        self.optimizer_tab.optimization_updated.connect(self.benchmark_tab.set_optimization)
        self.calibration_tab.calibration_updated.connect(self.benchmark_tab.set_calibration_result)
        self.calibration_tab.physical_updated.connect(self.benchmark_tab.set_physical_calibration)
        self.benchmark_tab.set_physical_calibration(self.calibration_tab.physical_df)
        self._runners = (
            self.vision_tab.runner, self.optimizer_tab.runner, self.optimizer_tab.surface_runner,
            self.benchmark_tab.runner, self.benchmark_tab.figure_runner,
            self.calibration_tab.runner, self.calibration_tab.export_runner,
            self.agent_tab.runner, self.agent_tab.test_runner, self.vision_tab.spray.runner,
        )
        for runner in self._runners:
            runner.finished.connect(self._finish_close)
        self.display_case(next(iter(self.datasets)))
        if load_demo:
            self.vision_tab.load_demo()

    def _brand_banner(self):
        banner = QFrame()
        banner.setObjectName("brand")
        layout = QVBoxLayout(banner)
        layout.setContentsMargins(17, 9, 17, 11)
        layout.setSpacing(2)
        layout.addWidget(label("LeafDrop AI", "brandTitle"))
        layout.addWidget(label(_SUBTITLE, "brandSubtitle"))
        return banner

    def _dataset_panel(self):
        panel, layout = card("配方数据")
        panel.setFixedWidth(238)
        self.case_combo = compact_combo(13)
        self.case_combo.setAccessibleName("配方案例")
        for key, meta in BUILTIN_CASES.items():
            self.case_combo.addItem(_CASE_LABELS[key], key)
            self.case_combo.setItemData(self.case_combo.count() - 1, meta["title"], Qt.ItemDataRole.ToolTipRole)
        self.case_combo.addItem("导入配方数据…", None)
        self.case_combo.currentIndexChanged.connect(self._case_changed)
        layout.addWidget(self.case_combo)
        self.sample_count = label("", "notice")
        self.sample_count.setAccessibleName("当前样本数")
        layout.addWidget(self.sample_count)
        self.import_button = button("导入 CSV / XLSX", self._choose_import, primary=True)
        self.template_button = button("导出 Excel 模板", self._choose_template)
        self.restore_button = button("还原内置案例", self.restore_builtin_dataset)
        for control in (self.import_button, self.template_button, self.restore_button):
            layout.addWidget(control)
        self.disclaimer = label("", "muted")
        layout.addWidget(self.disclaimer)
        layout.addStretch()
        return panel

    def _create_menus(self):
        file_menu = self.menuBar().addMenu("文件")
        file_menu.addAction("导入配方数据…", self._choose_import)
        file_menu.addAction("导出配方模板…", self._choose_template)
        file_menu.addSeparator()
        file_menu.addAction("退出", self.close)

        module_menu = self.menuBar().addMenu("功能模块")
        self.module_actions = []
        for index, title in enumerate(_TABS):
            action = QAction(title, self)
            action.setShortcut(QKeySequence(f"Ctrl+{index + 1}"))
            action.triggered.connect(lambda checked=False, page=index: self.tabs.setCurrentIndex(page))
            module_menu.addAction(action)
            self.module_actions.append(action)

        help_menu = self.menuBar().addMenu("帮助")
        help_menu.addAction("核心算法公式", self.show_formulas)
        help_menu.addAction("便携硬件改装与 SOP", self.show_hardware_sop)
        help_menu.addAction("关于 LeafDrop AI", self.show_about)

    def _case_changed(self):
        case = self.case_combo.currentData()
        if case is None:
            self._choose_import()
            if self.dataset_meta is not None:
                self._select_case(self.dataset_meta["key"])
        else:
            self.display_case(case)

    def _select_case(self, key):
        with QSignalBlocker(self.case_combo):
            self.case_combo.setCurrentIndex(self.case_combo.findData(key))

    def _set_dataset(self, frame, meta, *, custom=True):
        key = meta["key"]
        self.datasets[key] = frame, meta
        if custom:
            self.custom_cases.add(key)
        else:
            self.custom_cases.discard(key)
        self.display_case(key)

    def display_case(self, key):
        """让选中案例的实际数据同时驱动所有依赖页。"""
        self.workspace.invalidate()
        frame, meta = self.datasets[key]
        self.dataset_df, self.dataset_meta = frame, meta
        self._select_case(meta["key"])
        self.sample_count.setText(f"{len(frame)} 组配方试验")
        self.disclaimer.setText(meta["data_disclaimer"])
        self.optimizer_tab.set_dataset(frame, meta)
        self.vision_tab.set_dataset_context(frame, meta)
        self.benchmark_tab.set_dataset(frame, meta)

    def _on_sample_appended(self, frame):
        self._set_dataset(frame, {**self.dataset_meta, "n_runs": len(frame)})
        self.statusBar().showMessage(f"实测样本已写入当前配方表 · 共 {len(frame)} 组试验", 6000)

    def restore_builtin_dataset(self):
        """重新加载当前案例的内置演示配方表。"""
        key = self.dataset_meta["key"] if self.dataset_meta is not None else next(iter(BUILTIN_CASES))
        self._set_dataset(*load_builtin_dataset(key), custom=False)

    def _choose_import(self):
        path, _ = QFileDialog.getOpenFileName(self, "导入配方数据", "", "配方数据 (*.csv *.xlsx)")
        if path:
            try:
                self.import_dataset_from_path(path)
            except (OSError, ValueError) as error:
                QMessageBox.critical(self, "导入配方数据", str(error))

    def import_dataset_from_path(self, path):
        """由 Stage 1 按字段识别案例并校验后更新各模块。"""
        self._set_dataset(*load_user_dataset(Path(path)))
        self.statusBar().showMessage(f"已导入 {Path(path).name} · {len(self.dataset_df)} 组配方试验", 6000)

    def _choose_template(self):
        save_with_dialog(self, "导出配方模板", "LeafDrop_配方模板.xlsx", "Excel (*.xlsx)", self.export_template_to_path)

    def export_template_to_path(self, path):
        """将当前案例的示例与字段说明导出为 Excel 模板。"""
        destination = Path(path)
        destination.write_bytes(generate_excel_template(self.dataset_meta["key"]))
        return destination

    def _show_help(self, title, text):
        dialog = QDialog(self)
        dialog.setWindowTitle(title)
        dialog.resize(690, 510)
        layout = QVBoxLayout(dialog)
        content = QPlainTextEdit(text)
        content.setReadOnly(True)
        content.setAccessibleName(title)
        layout.addWidget(content)
        buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        buttons.button(QDialogButtonBox.StandardButton.Close).setText("关闭")
        buttons.rejected.connect(dialog.reject)
        layout.addWidget(buttons)
        dialog.exec()
        dialog.deleteLater()

    def show_formulas(self):
        """打开描述各模块实际计算口径的公式对话框。"""
        self._show_help("核心算法公式", _FORMULAS)

    def show_hardware_sop(self):
        """打开便携采集装置预算与滴液 SOP。"""
        self._show_help("便携硬件改装与 SOP", _HARDWARE)

    def show_about(self):
        """显示应用定位以及内置数据的来源。"""
        QMessageBox.about(self, "关于 LeafDrop AI", f"LeafDrop AI v1.6.0（原生 Windows 桌面版）\n{_SUBTITLE}\n\n{self.dataset_meta['data_disclaimer']}")

    def ask_spray(self):
        from agent.orchestrator import SPRAY_REQUEST
        agent = self.agent_tab
        if agent.runner.busy or agent.pending or agent.input.toPlainText().strip():
            QMessageBox.information(self, "AI 助手", "请先完成助手中未结束的任务或草稿。")
            return
        if QMessageBox.question(self,"Agent 解读","向已配置模型发送本次统计摘要和解读要求？不发送原图、路径或历史对话。") != QMessageBox.StandardButton.Yes:
            return
        self.tabs.setCurrentWidget(agent)
        agent.fill_prompt(SPRAY_REQUEST)
        agent.send_message()

    def wait_for_background_tasks(self, timeout_ms=15000):
        """在一个共享时限内等待所有模块的线程回收。"""
        deadline = monotonic() + max(0, timeout_ms) / 1000
        QCoreApplication.processEvents()
        while busy := next((runner for runner in self._runners if runner.busy), None):
            remaining = ceil((deadline - monotonic()) * 1000)
            if remaining <= 0 or not busy.wait_all(remaining):
                return False
        return True

    def _finish_close(self):
        if self._closing and not any(runner.busy for runner in self._runners):
            QTimer.singleShot(0, self.close)

    def closeEvent(self, event):
        """拒绝在后台工作尚未回收时关闭，并在最后一条线程退出后重试。"""
        if not self._closing:
            self._closing = True
            self.agent_tab.prepare_close()
            self.vision_tab.prepare_close()
            self.optimizer_tab.prepare_close()
            # 取消后仍须投递排队中的工作区调用，不能在 GUI 线程直接 join。
            if self.agent_tab.runner.busy or self.agent_tab.test_runner.busy:
                self.wait_for_background_tasks(150)
        if any(runner.busy for runner in self._runners):
            event.ignore()
            self.centralWidget().setEnabled(False)
            self.menuBar().setEnabled(False)
            self.statusBar().showMessage("正在等待后台任务完成，随后自动关闭。")
        else:
            super().closeEvent(event)
