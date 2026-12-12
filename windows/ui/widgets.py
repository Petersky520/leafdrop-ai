"""Qt 图表、预览、台账与可回收后台任务的通用组件。"""

from collections.abc import Callable
from numbers import Integral, Real
from pathlib import Path

import numpy as np
import pandas as pd
from PySide6.QtCore import QEvent, QEventLoop, QObject, QThread, QTimer, Qt, Signal, Slot
from PySide6.QtGui import QColor, QImage, QPixmap
from PySide6.QtWidgets import (
    QComboBox, QDoubleSpinBox, QFileDialog, QFrame, QHeaderView, QLabel, QMessageBox, QPushButton,
    QScrollArea, QSizePolicy, QTableWidget, QTableWidgetItem, QToolButton, QVBoxLayout, QWidget,
)
from matplotlib import rcParams
from matplotlib.backends.backend_qtagg import FigureCanvasQTAgg, NavigationToolbar2QT
from matplotlib.figure import Figure

from core.formulation_db import get_adjuvant
from core.report_export import LEDGER_LABELS
from ui.theme import TIER_COLORS


rcParams["font.family"] = "sans-serif"
rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Noto Sans CJK SC", "DejaVu Sans"]
rcParams["axes.unicode_minus"] = False

FIT_METHOD_LABELS = {
    "ellipse": "椭圆切线法 (推荐)", "circle": "Taubin 圆拟合",
    "height_width": "θ/2 高宽法", "polynomial": "局部多项式切线",
}


def label(text="", role="", *, wrap=True):
    """创建以纯文本显示的主题标签。"""
    widget = QLabel(text)
    widget.setTextFormat(Qt.TextFormat.PlainText)
    widget.setWordWrap(wrap)
    if role:
        widget.setObjectName(role)
    return widget


def button(text, callback, *, primary=False):
    """创建调用无参数回调的主题按钮。"""
    widget = QPushButton(text)
    if primary:
        widget.setProperty("primary", True)
    widget.clicked.connect(lambda: callback())
    return widget


def card(title=""):
    """返回带可选标题的卡片及其纵向布局。"""
    widget = QFrame()
    widget.setObjectName("card")
    layout = QVBoxLayout(widget)
    layout.setContentsMargins(12, 11, 12, 11)
    if title:
        layout.addWidget(label(title, "heading"))
    return widget, layout


def scroll_area(content):
    """用原生滚动区容纳可伸缩的页面内容。"""
    content.setObjectName("workspace")
    area = QScrollArea()
    area.setWidgetResizable(True)
    area.setWidget(content)
    return area


def adjuvant_label(key_or_name):
    """返回库中助剂的中英文名称，保留自定义材料的原名。"""
    record = get_adjuvant(key_or_name)
    return f"{record['name_zh']} · {record['name_en']}" if record else str(key_or_name)


def decimal_input(value, *, minimum=0, maximum=1_000_000_000, decimals=3, step=1):
    """创建有界数值输入，在用户完成输入时更新。"""
    control = QDoubleSpinBox()
    control.setDecimals(decimals)
    control.setRange(minimum, maximum)
    control.setSingleStep(step)
    control.setValue(value)
    control.setKeyboardTracking(False)
    return control


def compact_combo(minimum_characters=12):
    """根据布局调整宽度，长选项通过展开列表完整显示。"""
    control = QComboBox()
    control.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
    control.setMinimumContentsLength(minimum_characters)
    return control


def ledger_frame(ledger):
    """将核心引擎的账本字段转换为用于显示的两列表。"""
    return pd.DataFrame(
        [(LEDGER_LABELS.get(key, key), value) for key, value in ledger.items() if key != "assumptions"],
        columns=["核算项目", "测算结果"],
    )


def save_with_dialog(parent, title, filename, file_filter, export):
    """选择本地保存路径并执行导出，保留建议的文件扩展名。"""
    path, _ = QFileDialog.getSaveFileName(parent, title, filename, file_filter)
    if not path:
        return
    destination = Path(path)
    if not destination.suffix:
        destination = destination.with_suffix(Path(filename).suffix)
    try:
        export(destination)
    except (OSError, ValueError) as error:
        QMessageBox.critical(parent, title, str(error))


class Collapsible(QWidget):
    """带原生展开和收起按钮的内容区。"""

    def __init__(self, title, content, *, expanded=False):
        super().__init__()
        self.content = content
        self.toggle = QToolButton()
        self.toggle.setText(title)
        self.toggle.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonTextBesideIcon)
        self.toggle.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        self.toggle.setCheckable(True)
        self.toggle.toggled.connect(self.set_expanded)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(self.toggle)
        layout.addWidget(content)
        self.set_expanded(expanded)

    def set_expanded(self, expanded):
        """同步展开状态、箭头方向与内容可见性。"""
        self.toggle.setChecked(expanded)
        self.toggle.setArrowType(Qt.ArrowType.DownArrow if expanded else Qt.ArrowType.RightArrow)
        self.content.setVisible(expanded)


class KpiCard(QFrame):
    """显示一项关键指标、数值和可选说明。"""

    def __init__(self, title, value="—", detail=""):
        super().__init__()
        self.setObjectName("kpi")
        self.setAccessibleName(title)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(10, 8, 10, 8)
        layout.setSpacing(3)
        layout.addWidget(label(title, "kpiTitle"))
        self.value_label = label(str(value), "kpiValue")
        self.detail_label = label("", "muted")
        layout.addWidget(self.value_label)
        layout.addWidget(self.detail_label)
        self.set_detail(detail)

    def set_value(self, value):
        """更新指标数值。"""
        self.value_label.setText(str(value))

    def set_detail(self, detail):
        """更新说明，在说明为空时释放布局空间。"""
        self.detail_label.setText(detail)
        self.detail_label.setVisible(bool(detail))


class _ChartToolbar(NavigationToolbar2QT):
    toolitems = tuple(
        item for item in NavigationToolbar2QT.toolitems
        if item[0] in ("Home", "Back", "Forward", "Pan", "Zoom")
    )


class MplCanvas(QWidget):
    """内嵌 QtAgg 画布和原生缩放、平移及视图导航工具栏。"""

    def __init__(self, description, *, min_height=290):
        super().__init__()
        self.figure = Figure(figsize=(6.4, min_height / rcParams["figure.dpi"]),
                             layout="constrained", facecolor="white")
        self.canvas = FigureCanvasQTAgg(self.figure)
        self.canvas.setAccessibleName(description)
        self.canvas.setMinimumSize(220, min_height)
        self.toolbar = _ChartToolbar(self.canvas, self, coordinates=False)
        for action in self.toolbar.actions():
            if action.text() in {"Home", "Back", "Forward", "Pan", "Zoom"}:
                action.setToolTip({
                    "Home": "恢复初始视图", "Back": "上一视图", "Forward": "下一视图",
                    "Pan": "平移视图", "Zoom": "框选缩放",
                }[action.text()])
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)
        layout.addWidget(self.canvas, 1)
        layout.addWidget(self.toolbar, alignment=Qt.AlignmentFlag.AlignHCenter)

    def clear_and_draw(self, draw_fn: Callable[[Figure], None]):
        """在 Qt 界面线程替换图形并请求重绘。"""
        self.figure.clear()
        draw_fn(self.figure)
        self.toolbar.update()
        self.canvas.draw_idle()


class DropPreviewCard(QFrame):
    """从原始像素生成适配当前屏幕像素比的等比预览。"""

    def __init__(self, title, *, min_height=220):
        super().__init__()
        self.setObjectName("card")
        self._source = QImage()
        self.image_label = label("等待加载图像", "dropPreview")
        self.image_label.setAccessibleName(title)
        self.image_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.image_label.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Expanding)
        self.image_label.setMinimumHeight(min_height)
        self.image_label.installEventFilter(self)
        layout = QVBoxLayout(self)
        layout.addWidget(label(title, "heading"))
        layout.addWidget(self.image_label, 1)

    @property
    def has_image(self):
        """返回是否已载入有效源图。"""
        return not self._source.isNull()

    def set_image(self, image: np.ndarray | bytes | None):
        """显示 uint8 BGR 矩阵、PNG 字节，或恢复空状态。"""
        source = QImage()
        if isinstance(image, np.ndarray):
            if image.ndim != 3 or image.shape[2] != 3 or image.dtype != np.uint8 or not image.size:
                raise ValueError("预览图像须为非空 uint8 BGR 矩阵。")
            pixels = np.ascontiguousarray(image)
            height, width = pixels.shape[:2]
            source = QImage(pixels.data, width, height, pixels.strides[0], QImage.Format.Format_BGR888).copy()
        elif image is not None:
            source = QImage.fromData(image, "PNG")
            if source.isNull():
                raise ValueError("无法解码预览图像的 PNG 字节。")
        self._source = source
        if self.has_image:
            self._scale_image()
        else:
            self.image_label.setText("等待加载图像")

    def _scale_image(self):
        if self.has_image:
            ratio = self.image_label.devicePixelRatioF()
            bounds = self.image_label.contentsRect()
            pixmap = QPixmap.fromImage(self._source.scaled(
                max(1, round(bounds.width() * ratio)), max(1, round(bounds.height() * ratio)),
                Qt.AspectRatioMode.KeepAspectRatio, Qt.TransformationMode.SmoothTransformation,
            ))
            pixmap.setDevicePixelRatio(ratio)
            self.image_label.setPixmap(pixmap)

    def eventFilter(self, watched, event):
        """在布局尺寸或屏幕像素比变化后重新缩放原图。"""
        if watched is self.image_label and event.type() in (
            QEvent.Type.Resize, QEvent.Type.Show, QEvent.Type.DevicePixelRatioChange,
        ):
            self._scale_image()
        return super().eventFilter(watched, event)


class DataFrameTable(QTableWidget):
    """只读表格，按字段显示风险色标、数值与完整内容提示。"""

    def __init__(self, description, *, min_height=145):
        super().__init__()
        self.setAccessibleName(description)
        self.frame = pd.DataFrame()
        self.setEditTriggers(QTableWidget.EditTrigger.NoEditTriggers)
        self.setAlternatingRowColors(True)
        self.setWordWrap(False)
        self.setShowGrid(False)
        self.setMinimumHeight(min_height)
        self.verticalHeader().hide()
        self.verticalHeader().setDefaultSectionSize(27)
        header = self.horizontalHeader()
        header.setSectionResizeMode(QHeaderView.ResizeMode.Interactive)
        header.setResizeContentsPrecision(75)
        header.setMaximumSectionSize(320)

    def set_frame(self, frame, *, tier_column=None, labels=None, formatters=None):
        """填充数据并保留原始字段，允许按列自定义显示文本。"""
        self.frame = frame
        labels = labels or {}
        formatters = formatters or {}
        columns = list(frame.columns)
        self.setUpdatesEnabled(False)
        try:
            self.clearContents()
            self.setRowCount(len(frame))
            self.setColumnCount(len(columns))
            self.setHorizontalHeaderLabels([str(labels.get(column, column)) for column in columns])
            for row, values in enumerate(frame.itertuples(index=False, name=None)):
                for column, (key, value) in enumerate(zip(columns, values)):
                    text = formatters[key](value) if key in formatters else self._format(key, value)
                    item = QTableWidgetItem(text)
                    if isinstance(value, Real):
                        item.setTextAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
                    if item.text():
                        item.setToolTip(item.text() if key == "improves_pareto" else str(value))
                    if key == tier_column and item.text() in TIER_COLORS:
                        foreground, background = TIER_COLORS[item.text()]
                        item.setForeground(QColor(foreground))
                        item.setBackground(QColor(background))
                    self.setItem(row, column, item)
            self.resizeColumnsToContents()
            for column in range(len(columns)):
                self.setColumnWidth(column, min(320, max(self.columnWidth(column) + 12, 72)))
        finally:
            self.setUpdatesEnabled(True)

    @staticmethod
    def _format(key, value):
        if pd.api.types.is_scalar(value) and pd.isna(value):
            return ""
        if isinstance(value, Real) and not isinstance(value, Integral):
            return f"{value:.1%}" if key == "improves_pareto" else f"{value:.6g}"
        return str(value)


class WorkerThread(QThread):
    """在工作线程执行纯数据任务，并发出结果或错误。"""

    succeeded = Signal(object)
    failed = Signal(str)

    def __init__(self, task, parent=None):
        super().__init__(parent)
        self._task = task

    def run(self):
        """执行任务，确保异常能够在界面线程中展示。"""
        try:
            result = self._task()
        except Exception as error:
            self.failed.emit(str(error) or type(error).__name__)
        else:
            self.succeeded.emit(result)


class AsyncTaskRunner(QObject):
    """串行运行后台任务，并在回收线程后通知所属模块。"""

    succeeded = Signal(object)
    failed = Signal(str)
    finished = Signal()

    def __init__(self, parent=None):
        super().__init__(parent)
        self._thread = None

    @property
    def busy(self):
        """线程尚未回收时返回 True。"""
        return self._thread is not None

    def start(self, task) -> bool:
        """启动任务，运行中返回 False 并保留原任务。"""
        if self.busy:
            return False
        thread = WorkerThread(task, self)
        queued = Qt.ConnectionType.QueuedConnection
        thread.succeeded.connect(self._on_success, queued)
        thread.failed.connect(self._on_failure, queued)
        thread.finished.connect(self._reap, queued)
        self._thread = thread
        thread.start()
        return True

    @Slot(object)
    def _on_success(self, result):
        self.succeeded.emit(result)

    @Slot(str)
    def _on_failure(self, message):
        self.failed.emit(message)

    @Slot()
    def _reap(self):
        thread = self._thread
        thread.wait()
        self._thread = None
        thread.deleteLater()
        self.finished.emit()

    def wait_all(self, timeout_ms=15000) -> bool:
        """保持 Qt 事件投递，等到线程回收或到达毫秒期限。"""
        if not self.busy:
            return True
        loop = QEventLoop()
        timer = QTimer()
        timer.setSingleShot(True)
        timer.timeout.connect(loop.quit)

        def quit_when_idle():
            if not self.busy:
                loop.quit()

        self.finished.connect(quit_when_idle)
        try:
            timer.start(max(0, timeout_ms))
            loop.exec()
        finally:
            self.finished.disconnect(quit_when_idle)
        return not self.busy
