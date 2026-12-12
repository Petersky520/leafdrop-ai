"""液滴接触角视觉测量、动态铺展分析与配方回写。"""

from dataclasses import dataclass
from functools import partial
from pathlib import Path
from time import time

import numpy as np
import pandas as pd
from PySide6.QtCore import QFileSystemWatcher, QSignalBlocker, QTimer, Qt, Signal
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QFileDialog, QFormLayout, QGridLayout, QHBoxLayout,
    QInputDialog, QSlider, QVBoxLayout, QWidget,
)

from core.camera import (
    IMAGE_EXTENSIONS, FolderDropTracker, capture_camera_frame, extract_video_frames,
    list_camera_devices, list_image_files, load_image_bgr,
)
from core.contact_angle import (
    DEMO_PRESETS, analyze_image_sequence, generate_demo_droplet, measure_contact_angle,
    render_annotated_image, write_image_png,
)
from core.formulation_db import append_measured_sample, is_high_risk_adjuvant
from core.report_export import export_wetting_report_html
from ui.tab_spray import SprayPanel
from core.spray import demo as spray_demo
from core.spray_report import inspect_photo
from ui.theme import ACCENT, PRIMARY, WETTING_TIER_COLORS
from ui.widgets import (
    FIT_METHOD_LABELS, AsyncTaskRunner, Collapsible, DataFrameTable, DropPreviewCard, KpiCard,
    MplCanvas, adjuvant_label, button, card, compact_combo, decimal_input, label, save_with_dialog, scroll_area,
)


SEQUENCE_LABELS = {
    "perspective_mode": "测量视角", "frame_index": "帧序号", "t_s": "时间 (s)", "theta_avg": "平均角 (°)", "theta_left": "左角 (°)",
    "theta_right": "右角 (°)", "theta_asymmetry": "左右角差 (°)", "base_width_px": "基线宽度 (px)",
    "drop_height_px": "液滴高度 (px)", "baseline_tilt_deg": "基线倾角 (°)",
    "spreading_factor": "铺展因子 β", "wetting_grade": "润湿等级",
}


@dataclass
class _Reading:
    source: str
    image: np.ndarray
    measurement: dict | None = None
    annotated: np.ndarray | None = None
    sequence: dict | None = None
    error: str = ""
    spray: tuple | None = None


def _photo(image, source, parameters, options):
    mode,cut,area = options
    sample = image[::4,::4].astype(np.int16)
    b,g,r = (sample[:,:,i] for i in range(3))
    green = (g>=40) & (g-r>=6) & (g-b>=12)
    if mode == "spray" or (mode == "auto" and green.mean() >= .12):
        return _Reading(source,image,spray=inspect_photo(image,cut,area))
    return _single_frame(image,source,parameters)


def _single_frame(image, source, parameters):
    try:
        result = measure_contact_angle(image, **parameters)
        return _Reading(source, image, result, render_annotated_image(image, result))
    except ValueError as error:
        return _Reading(source, image, error=str(error))


def _sequence(items, times, source, parameters):
    result = analyze_image_sequence(items, timestamps_s=times, **parameters)
    last = int(np.argmax(times)) if times is not None else len(items) - 1
    image = items[last]
    if isinstance(image, Path):
        image = load_image_bgr(image)
    reading = _single_frame(image, source, parameters)
    reading.sequence = result
    return reading


def _demo(key, parameters):
    demo = generate_demo_droplet(key)
    source = f"合成示例 · {demo['title']}"
    if "image_bgr" in demo:
        return _single_frame(demo["image_bgr"], source, parameters)
    return _sequence(demo["frames"], demo["timestamps_s"], source, parameters)


def _batch(folder, parameters):
    source = f"文件夹 · {Path(folder).name} · 按文件名排序，每帧间隔 1 s"
    return _sequence(list_image_files(folder), None, source, parameters)


def _video(path, parameters):
    frames, times = extract_video_frames(path, sample_fps=2.0, max_frames=120)
    return _sequence(frames, times, f"视频 · {Path(path).name} · 按视频时间戳抽帧", parameters)


@dataclass
class _WatchScan:
    files: dict
    retries: dict
    reading: _Reading | None
    errors: list


def _scan_watch(tracker, files, retries, started_at, parameters):
    """检查落盘图片，给尚未写完的文件有限次重试机会。"""
    attempts = {**retries, **dict.fromkeys(tracker.scan_new_files(), 3)}
    files = {path: timestamp for path, timestamp in files.items() if path.is_file()}
    retries, errors, reading = {}, [], None
    for path, remaining in attempts.items():
        files.pop(path, None)
        if not path.is_file():
            continue
        try:
            timestamp = max(0.0, path.stat().st_mtime - started_at)
            candidate = _single_frame(load_image_bgr(path), f"监控 · {path.name}", parameters)
            if candidate.measurement is None:
                raise ValueError(candidate.error)
        except (OSError, ValueError) as error:
            if remaining > 1:
                retries[path] = remaining - 1
            else:
                errors.append(f"{path.name}：{error}")
            continue
        files[path] = max(timestamp, max(files.values(), default=-0.001) + 0.001)
        reading = candidate

    if reading is not None:
        source = f"监控 · {tracker.folder.name} · 按图片落盘时间"
        try:
            reading.sequence = analyze_image_sequence(
                list(files), timestamps_s=list(files.values()), **parameters,
            )
            reading.source = f"{source} · 最新 {reading.source.removeprefix('监控 · ')}"
        except (ValueError, RuntimeError) as error:
            errors.append(f"动态序列分析未完成：{error}")
    return _WatchScan(files, retries, reading, errors)


class VisionTab(QWidget):
    """在同一模块接收图像、复核测量与提交实测配方记录。"""

    measurement_updated = Signal(object)
    sample_appended = Signal(object)
    sequence_updated = Signal(object)
    settings_changed = Signal()

    def __init__(self, *, autoload=True):
        super().__init__()
        self.last_measurement = None
        self.last_sequence = None
        self.annotated_image = None
        self._source_image = None
        self._source = ""
        self._frame = self._meta = None
        self._job = ""
        self._closing = False
        self._recalculate_pending = False
        self._watch_pending = False
        self._tracker = self._task_tracker = None
        self._watch_files, self._watch_retries = {}, {}
        self._watch_started_at = 0.0
        self._devices = None

        self.runner = AsyncTaskRunner(self)
        self.runner.succeeded.connect(self._on_result)
        self.runner.failed.connect(self._on_error)
        self.runner.finished.connect(self._after_task)
        self._watcher = QFileSystemWatcher(self)
        self._watch_timer = QTimer(self, singleShot=True, interval=250)
        self._watch_timer.timeout.connect(self._scan_folder)
        self._watcher.directoryChanged.connect(self._watch_changed)
        self._recalculate_timer = QTimer(self, singleShot=True, interval=180)
        self._recalculate_timer.timeout.connect(self.recalculate)

        content = QWidget()
        body = QVBoxLayout(content)
        body.addWidget(self._acquisition_panel())
        self.spray = SprayPanel()
        self.spray.setMinimumHeight(570)
        self.spray.hide()
        self.spray.runner.finished.connect(self._update_actions)
        body.addWidget(self.spray)
        self.angle_panel = self._measurement_panel()
        body.addWidget(self.angle_panel)
        body.addWidget(self._sequence_panel())
        self.append_panel = self._append_panel()
        body.addWidget(self.append_panel)
        body.addStretch()
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll_area(content))
        self._update_actions()
        if autoload:
            self.load_demo()

    def _acquisition_panel(self):
        panel, layout = card("拍测 · 绿叶雾滴自动统计，侧视剪影测角")
        self.image_button = button("打开照片", self._choose_image, primary=True)
        self.batch_button = button("批量分析文件夹", self._choose_batch)
        self.video_button = button("导入铺展视频", self._choose_video)
        self.watch_button = button("开启文件夹监控", self._toggle_watch)
        self.camera_button = button("USB 摄像头抓拍", self._probe_cameras)
        self.demo_combo = QComboBox()
        self.demo_combo.setAccessibleName("加载内置示例")
        for key, preset in DEMO_PRESETS.items():
            self.demo_combo.addItem(preset["title"], key)
            self.demo_combo.setItemData(self.demo_combo.count() - 1, preset["description"], Qt.ItemDataRole.ToolTipRole)
        self.demo_combo.currentIndexChanged.connect(self._demo_tooltip)
        self._demo_tooltip()
        self.demo_button = button("加载示例", self.load_demo)
        actions = QGridLayout()
        for index, control in enumerate((
            self.image_button, self.batch_button, self.video_button, self.watch_button, self.camera_button,
        )):
            actions.addWidget(control, index // 3, index % 3)
        for column in range(3):
            actions.setColumnStretch(column, 1)
        demo = QHBoxLayout()
        demo.addWidget(self.demo_combo, 1)
        demo.addWidget(self.demo_button)
        actions.addLayout(demo, 1, 2)
        layout.addLayout(actions)

        mode_row = QHBoxLayout()
        self.photo_mode = QComboBox()
        for text,key in [("自动识别","auto"),("叶面雾滴","spray"),("侧视测角","angle")]:
            self.photo_mode.addItem(text,key)
        mode_row.addWidget(label("单拍或选图",wrap=False))
        mode_row.addWidget(self.photo_mode,1)
        self.spray_demo_button = button("叶面雾滴示例",self.load_spray_demo)
        mode_row.addWidget(self.spray_demo_button)
        layout.addLayout(mode_row)
        self.fit_panel = QWidget()
        layout.addWidget(self.fit_panel)
        layout = QVBoxLayout(self.fit_panel)
        layout.setContentsMargins(0,0,0,0)
        polarity_form, method_form = QFormLayout(), QFormLayout()
        self.polarity_combo, self.method_combo = QComboBox(), QComboBox()
        self.polarity_combo.addItem("背光暗液滴剪影", "backlight_dark_drop")
        self.polarity_combo.addItem("亮液滴", "bright_drop")
        for method, title in FIT_METHOD_LABELS.items():
            self.method_combo.addItem(title, method)
        polarity_form.addRow("图像极性", self.polarity_combo)
        method_form.addRow("拟合方法", self.method_combo)
        parameters = QHBoxLayout()
        parameters.addLayout(polarity_form, 1)
        parameters.addLayout(method_form, 1)
        layout.addLayout(parameters)

        pitch = QHBoxLayout()
        self.pitch_mode = QComboBox()
        self.pitch_mode.addItems(["自动估计（平视 / 4°–32° 识别）", "指定俯角 (°)"])
        self.pitch_mode.setAccessibleName("相机俯角")
        self.pitch_spin = decimal_input(0, maximum=90, decimals=1, step=.1)
        self.pitch_spin.setSuffix("°")
        self.pitch_spin.setEnabled(False)
        self.pitch_mode.currentIndexChanged.connect(self._pitch_changed)
        self.pitch_spin.valueChanged.connect(self._parameters_changed)
        pitch.addWidget(label("相机俯角", wrap=False))
        pitch.addWidget(self.pitch_mode, 1)
        pitch.addWidget(self.pitch_spin)
        self.recalculate_button = button("立即重算当前图像", self.recalculate)
        pitch.addWidget(self.recalculate_button)
        layout.addLayout(pitch)

        offsets = QWidget()
        form = QFormLayout(offsets)
        self.y_offset_spin = decimal_input(0, minimum=-30, maximum=30, decimals=1)
        self.y_offset_spin.setSuffix(" px")
        self.tilt_offset_spin = decimal_input(0, minimum=-10, maximum=10, decimals=1, step=.1)
        self.tilt_offset_spin.setSuffix("°")
        self.y_offset_slider = self._offset_slider(form, "基线高度微调", self.y_offset_spin, 1)
        self.tilt_offset_slider = self._offset_slider(form, "基线倾角微调", self.tilt_offset_spin, 10)
        self.advanced_panel = Collapsible("高级基线微调", offsets)
        layout.addWidget(self.advanced_panel)
        self.polarity_combo.currentIndexChanged.connect(self._parameters_changed)
        self.method_combo.currentIndexChanged.connect(self._parameters_changed)
        return panel

    def _demo_tooltip(self):
        self.demo_combo.setToolTip(DEMO_PRESETS[self.demo_combo.currentData()]["description"])

    def _pitch_changed(self, index):
        self.pitch_spin.setEnabled(bool(index))
        self._parameters_changed()

    def _offset_slider(self, form, title, spin, factor):
        slider = QSlider(Qt.Orientation.Horizontal)
        slider.setAccessibleName(title)
        slider.setRange(round(spin.minimum() * factor), round(spin.maximum() * factor))
        slider.valueChanged.connect(
            spin.setValue if factor == 1 else lambda value: spin.setValue(value / factor),
        )
        def sync_slider(value):
            with QSignalBlocker(slider):
                slider.setValue(round(value * factor))

        spin.valueChanged.connect(sync_slider)
        spin.valueChanged.connect(self._parameters_changed)
        pair = QHBoxLayout()
        pair.addWidget(slider, 1)
        pair.addWidget(spin)
        form.addRow(title, pair)
        return slider

    def _measurement_panel(self):
        panel, layout = card("接触角测量")
        self.kpis = {
            "angle": KpiCard("平均接触角 θavg"), "sides": KpiCard("左右接触角 θL / θR"),
            "tilt": KpiCard("叶面基线倾角"), "wetting": KpiCard("润湿等级与铺展因子"),
        }
        grid = QGridLayout()
        for column, kpi in enumerate(self.kpis.values()):
            grid.addWidget(kpi, 0, column)
            grid.setColumnStretch(column, 1)
        layout.addLayout(grid)
        self.view_badge = label("", "notice")
        layout.addWidget(self.view_badge)
        self.view_badge.hide()
        self.status = label("打开液滴图像或加载示例。", "notice")
        self.warning_label, self.error_label = label("", "warning"), label("", "error")
        self.method_summary = label("", "muted")
        for widget in (self.status, self.warning_label, self.error_label, self.method_summary):
            layout.addWidget(widget)
        self.warning_label.hide()
        self.error_label.hide()
        previews = QHBoxLayout()
        self.original_preview = DropPreviewCard("原始拍摄图像")
        self.annotated_preview = DropPreviewCard("水平校正与亚像素拟合标注")
        previews.addWidget(self.original_preview, 1)
        previews.addWidget(self.annotated_preview, 1)
        layout.addLayout(previews)
        exports = QHBoxLayout()
        self.save_png_button = button("保存拟合标注图 (PNG)", lambda: save_with_dialog(
            self, "保存拟合标注图", "LeafDrop_拟合标注.png", "PNG (*.png)", self.export_annotated_to_path,
        ))
        self.save_html_button = button("导出离线检测报告 (HTML)", lambda: save_with_dialog(
            self, "导出离线检测报告", "LeafDrop_检测报告.html", "HTML (*.html)", self.export_html_to_path,
        ))
        exports.addWidget(self.save_png_button)
        exports.addWidget(self.save_html_button)
        exports.addStretch()
        layout.addLayout(exports)
        return panel

    def _sequence_panel(self):
        panel, layout = card("动态润湿序列")
        self.sequence_summary = label("", "notice")
        self.sequence_canvas = MplCanvas("动态润湿接触角曲线")
        self.sequence_table = DataFrameTable("逐帧接触角及润湿等级")
        for widget in (self.sequence_summary, self.sequence_canvas, self.sequence_table):
            layout.addWidget(widget)
        self.sequence_panel = panel
        panel.hide()
        return panel

    def _append_panel(self):
        panel, layout = card("将实测接触角追加至配方表")
        self.dataset_note = label("", "muted")
        layout.addWidget(self.dataset_note)
        self.feature_form = QFormLayout()
        self.feature_inputs = {}
        layout.addLayout(self.feature_form)
        self.retention_check = QCheckBox("录入实测滞留量 / 包封率")
        self.retention_spin = decimal_input(0)
        self.retention_spin.setEnabled(False)
        self.retention_check.toggled.connect(self.retention_spin.setEnabled)
        retention = QHBoxLayout()
        retention.addWidget(self.retention_check)
        retention.addWidget(self.retention_spin)
        retention.addStretch()
        layout.addLayout(retention)
        self.append_status = label("", "muted")
        layout.addWidget(self.append_status)
        self.append_button = button("将本次实测接触角追加至当前配方表", self.append_sample, primary=True)
        layout.addWidget(self.append_button, alignment=Qt.AlignmentFlag.AlignLeft)
        return panel

    def _parameters(self):
        return {
            "polarity": self.polarity_combo.currentData(), "method": self.method_combo.currentData(),
            "baseline_y_offset_px": self.y_offset_spin.value(),
            "baseline_tilt_offset_deg": self.tilt_offset_spin.value(),
            "camera_pitch_deg": self.pitch_spin.value() if self.pitch_mode.currentIndex() else None,
        }

    def apply_fit_settings(self, settings=None, **changes):
        """同步拟合参数，不触发额外测量。需要重算时调用 recalculate。"""
        values = {**self._parameters(), **(settings or {}), **changes}
        for name, combo in (("method", self.method_combo), ("polarity", self.polarity_combo)):
            index = combo.findData(values[name].lower())
            if index < 0:
                raise ValueError("拟合方法或图像极性无效。")
            combo.setCurrentIndex(index)
        self.y_offset_spin.setValue(values["baseline_y_offset_px"])
        self.tilt_offset_spin.setValue(values["baseline_tilt_offset_deg"])
        pitch = values["camera_pitch_deg"]
        self.pitch_mode.setCurrentIndex(int(pitch is not None))
        self.pitch_spin.setValue(abs(pitch or 0))
        self._recalculate_timer.stop()
        self._recalculate_pending = False

    def load_measurement_input(self, image=None, *, demo=None, measurement=None, sequence=None,
                               fit_settings=None, source="AI 助手 · 拍测结果"):
        """接收示例、原始 BGR 图像，或已在工作线程拟合的拍测与序列。"""
        if self.runner.busy or self._closing:
            return False
        if isinstance(image, str) and image in DEMO_PRESETS:
            demo = image
        if demo is not None:
            index = self.demo_combo.findData(demo)
            if index < 0:
                raise ValueError("未知液滴示例。")
            self.demo_combo.setCurrentIndex(index)
            source = f"合成示例 · {DEMO_PRESETS[demo]['title']}"
        if demo is not None and measurement is None:
            self.apply_fit_settings(dict(polarity="backlight_dark_drop", baseline_y_offset_px=0,
                                         baseline_tilt_offset_deg=0, camera_pitch_deg=None), **(fit_settings or {}))
            return self._start("new", partial(_demo, demo, self._parameters()), "正在测量示例…")
        self.apply_fit_settings(fit_settings)
        if measurement is not None:
            image = measurement["original_bgr"]
            annotated = render_annotated_image(image, measurement)
            self._show_reading(_Reading(source, image, measurement, annotated, sequence))
            return True
        if isinstance(image, (str, Path)):
            return self.load_image(image)
        if image is None:
            raise ValueError("请提供示例或液滴图像。")
        return self._start("new", partial(_photo, image, source, self._parameters(), self.photo_options()), "正在测量图像…")

    def _parameters_changed(self):
        self.settings_changed.emit()
        if not self._closing and (self._source_image is not None or self.runner.busy):
            self._recalculate_timer.start()

    def _start(self, kind, task, status):
        if self._closing or self.runner.busy or self.spray.runner.busy:
            return False
        if kind == "new":
            self.spray.available = False
            self.spray.setEnabled(False)
        self._job = kind
        self.error_label.hide()
        self.status.setText(status)
        started = self.runner.start(task)
        self._update_actions()
        return started

    def _update_actions(self):
        idle = not self.runner.busy and not self._closing and not self.spray.runner.busy
        has_result = self.last_measurement is not None
        for control in (self.image_button, self.batch_button, self.video_button, self.camera_button, self.demo_button, self.spray_demo_button, self.photo_mode):
            control.setEnabled(idle)
        self.recalculate_button.setEnabled(idle and self._source_image is not None)
        self.save_png_button.setEnabled(idle and has_result)
        self.save_html_button.setEnabled(idle and has_result)
        allowed = self._can_append_angle()
        self.append_button.setEnabled(idle and allowed and self._frame is not None)
        if (has_result and not allowed) or (self.last_sequence or {}).get("has_top_down_fallback"):
            self.append_status.setText("含顶视画面，仅作铺展尺寸参考，不能写回接触角。请切换到有效的侧拍单帧。")
        elif self.append_status.text().startswith("含顶视画面"):
            self.append_status.clear()

    def _can_append_angle(self):
        return (self.last_measurement is not None and self.last_measurement.get("can_append_angle", True)
                and self.last_measurement.get("perspective_mode") != "TOP_DOWN_FALLBACK"
                and not (self.last_sequence or {}).get("has_top_down_fallback"))

    def load_demo(self, preset_key=None):
        """加载一套合成静态或动态示例，并恢复示例的极性与基线设置。"""
        return self.load_measurement_input(demo=preset_key or self.demo_combo.currentData())

    def photo_options(self):
        return self.photo_mode.currentData(), self.spray.cut.value(), self.spray.area.value()

    def load_spray_demo(self):
        return self._start("new",partial(_photo,spray_demo(),"合成示例",self._parameters(),("auto",26,20)),
                           "正在分析叶面雾滴…")

    def load_image(self, path):
        """后台解码单张图像并进行四法测角。"""
        parameters = self._parameters()

        options = self.photo_options()
        def measure():
            return _photo(load_image_bgr(path), f"图像 · {Path(path).name}", parameters, options)

        return self._start("new", measure, f"正在测量 {Path(path).name}…")

    def _choose_image(self):
        formats = " ".join(f"*{suffix}" for suffix in IMAGE_EXTENSIONS)
        path, _ = QFileDialog.getOpenFileName(self, "打开液滴图像", "", f"液滴图像 ({formats})")
        if path:
            self.load_image(path)

    def analyze_folder(self, folder_path):
        """在后台分析目录中自然排序的图像序列。"""
        return self._start("new", partial(_batch, folder_path, self._parameters()), "正在批量测量液滴图像…")

    def _choose_batch(self):
        if folder := QFileDialog.getExistingDirectory(self, "选择批量分析文件夹"):
            self.analyze_folder(folder)

    def analyze_video_file(self, path):
        """在后台按视频时间戳抽样并分析润湿序列。"""
        return self._start("new", partial(_video, path, self._parameters()), "正在抽取视频帧并测量…")

    def _choose_video(self):
        path, _ = QFileDialog.getOpenFileName(self, "打开铺展视频", "", "铺展视频 (*.mp4 *.avi *.mov *.mkv)")
        if path:
            self.analyze_video_file(path)

    def _probe_cameras(self):
        self._start("devices", list_camera_devices, "正在检查 USB 摄像头…")

    def _select_camera(self, devices):
        if not devices:
            self.status.setText("未检测到可用 USB 摄像头。请检查设备连接，也可以打开本地液滴图像。")
            return
        names = [device["name"] for device in devices]
        name = names[0]
        if len(devices) > 1:
            name, accepted = QInputDialog.getItem(self, "USB 摄像头", "选择抓拍设备", names, 0, False)
            if not accepted:
                self.status.setText("已取消抓拍。")
                return
        index = devices[names.index(name)]["index"]
        parameters = self._parameters()

        options = self.photo_options()
        def capture():
            return _photo(capture_camera_frame(index), f"USB 抓拍 · {name}", parameters, options)

        self._start("new", capture, f"正在从 {name} 抓拍…")

    def recalculate(self):
        """按当前参数从未校正的原图重算最近一帧。"""
        self._recalculate_timer.stop()
        if self.runner.busy:
            self._recalculate_pending = True
            return False
        if self._source_image is None:
            return False
        return self._start("recalculate", partial(
            _single_frame, self._source_image, self._source, self._parameters(),
        ), "正在重算原图…")

    def _toggle_watch(self):
        if self._tracker is not None:
            self.stop_folder_watch()
        elif folder := QFileDialog.getExistingDirectory(self, "选择监控文件夹"):
            self.start_folder_watch(folder)

    def start_folder_watch(self, folder_path):
        """监控目录的后续新增或更新，已有文件作为初始快照。"""
        if self._closing:
            return False
        self.stop_folder_watch()
        tracker = FolderDropTracker(folder_path)
        try:
            tracker.scan_new_files()
            if not self._watcher.addPath(str(tracker.folder)):
                raise ValueError(f"无法监控目录：{tracker.folder}")
        except ValueError as error:
            self.error_label.setText(str(error))
            self.error_label.show()
            return False
        self._tracker = tracker
        self._watch_started_at = time()
        self.watch_button.setText("停止文件夹监控")
        self.error_label.hide()
        self.status.setText(f"正在监控 {tracker.folder}，等待新图像落盘。")
        self._watch_timer.start()
        return True

    def stop_folder_watch(self):
        """停止监控和重试，保留已经完成的测量与预览。"""
        active = self._tracker is not None
        self._watch_timer.stop()
        self._watch_pending = False
        if folders := self._watcher.directories():
            self._watcher.removePaths(folders)
        self._tracker = None
        self._watch_files, self._watch_retries = {}, {}
        self.watch_button.setText("开启文件夹监控")
        if active:
            self.status.setText("文件夹监控已停止。")

    def _watch_changed(self, folder):
        if self._tracker is not None and self._tracker.folder == Path(folder):
            self._watch_timer.start()

    def _scan_folder(self):
        if self._tracker is None or self._closing:
            return
        if self.runner.busy:
            self._watch_pending = True
            return
        self._task_tracker = self._tracker
        self._start("watch", partial(
            _scan_watch, self._tracker, self._watch_files, self._watch_retries,
            self._watch_started_at, self._parameters(),
        ), f"正在检查监控目录 · {self._tracker.folder.name}")

    def _on_result(self, result):
        if self._job == "devices":
            self._devices = result
            return
        if self._job == "watch":
            if self._tracker is not self._task_tracker:
                return
            self._watch_files, self._watch_retries = result.files, result.retries
            if result.reading is not None:
                self._show_reading(result.reading)
            else:
                self.status.setText(f"正在监控 {self._tracker.folder}，等待新图像落盘。")
            if result.errors:
                self.error_label.setText("\n".join(result.errors))
                self.error_label.show()
            if result.retries:
                self._watch_timer.start()
            return
        if self._job == "recalculate" and self.last_sequence:
            result.source += " · 末帧单独重算"
        self._show_reading(result)

    def _on_error(self, message):
        if self._job == "watch":
            if self._tracker is not self._task_tracker:
                return
            if not self._tracker.folder.is_dir():
                self.stop_folder_watch()
        elif self._job != "devices":
            self._display_spray(False)
            self._source_image = None
            self.original_preview.set_image(None)
            self._show_measurement(None, None)
            self._show_sequence(None, "")
        self.status.setText("未能完成采集或测量。")
        self.error_label.setText(message)
        self.error_label.show()

    def _after_task(self):
        devices, self._devices = self._devices, None
        self._update_actions()
        if self._closing:
            return
        if devices is not None:
            self._select_camera(devices)
        if self._recalculate_pending and not self.runner.busy:
            self._recalculate_pending = False
            self.recalculate()
        if self._watch_pending and not self.runner.busy:
            self._watch_pending = False
            self._scan_folder()

    def _display_spray(self, active):
        self.spray.setVisible(active)
        self.spray.setEnabled(True)
        if not active:
            self.spray.available = False
            self.spray.report = ""
            self.spray.base = self.spray.result = self.spray.full = None
        for panel in (self.angle_panel,self.append_panel,self.fit_panel):
            panel.setVisible(not active)

    def _show_reading(self, result):
        self._display_spray(result.spray is not None)
        if result.spray is not None:
            self._source_image = None
            self._source = ""
            self.original_preview.set_image(None)
            self._show_measurement(None,None)
            self._show_sequence(None,"")
            self.spray.ready((result.source,result.spray))
            return
        self._source_image, self._source = result.image, result.source
        self.original_preview.set_image(result.image)
        self._show_measurement(result.measurement, result.annotated)
        self._show_sequence(result.sequence, result.source)
        self.status.setText(result.source)
        self.error_label.setText(result.error)
        self.error_label.setVisible(bool(result.error))

    def _show_measurement(self, result, annotated):
        self.last_measurement, self.annotated_image = result, annotated
        self.annotated_preview.set_image(annotated)
        self.append_status.clear()
        self.kpis["sides"].set_detail("")
        self.kpis["wetting"].set_detail("")
        self.kpis["wetting"].detail_label.setStyleSheet("")
        if result is None:
            for kpi in self.kpis.values():
                kpi.set_value("—")
            self.method_summary.clear()
            self.warning_label.hide()
        elif result.get("perspective_mode") == "TOP_DOWN_FALLBACK" or not result.get("can_append_angle", True):
            for kpi in self.kpis.values():
                kpi.set_value("—")
            self.kpis["wetting"].set_detail(result["wetting_grade"])
            self.method_summary.setText(f"等效铺展直径 {result['base_width_px']:.1f} px · 短轴 {result['drop_height_px']:.1f} px")
            self.warning_label.setText("\n".join(result["warnings"]))
            self.warning_label.show()
        else:
            self.kpis["angle"].set_value(f"{result['theta_avg']:.1f}°")
            self.kpis["sides"].set_value(f"{result['theta_left']:.1f}° / {result['theta_right']:.1f}°")
            self.kpis["sides"].set_detail(f"不对称度 Δθ {result['theta_asymmetry']:.2f}°")
            self.kpis["tilt"].set_value(f"{result['baseline_tilt_deg']:+.2f}°")
            self.kpis["wetting"].set_value(f"β {result['spreading_factor']:.2f}")
            grade = result["wetting_grade"]
            self.kpis["wetting"].set_detail(grade)
            self.method_summary.setText(" · ".join(
                f"{title} {result[key]:.1f}°" for title, key in (
                    ("椭圆", "theta_ellipse_avg"), ("圆拟合", "theta_circle"), ("高宽法", "theta_height_width"),
                    ("多项式切线", "theta_poly_avg"),
                )
            ))
            self.warning_label.setText("\n".join(result["warnings"]))
            self.warning_label.setVisible(bool(result["warnings"]))
        self.view_badge.setVisible(result is not None)
        if result is not None:
            mode = result["perspective_mode"]
            if mode == "TOP_DOWN_FALLBACK":
                view = "顶视铺展参考 · 无接触角"
            elif mode == "OBLIQUE_CORRECTED":
                view = (f"俯拍透视校正 · 表观 {result['apparent_theta_avg']:.1f}° → 校正 {result['theta_avg']:.1f}°"
                        f"（俯角 {result['estimated_pitch_deg']:.1f}°）")
            else:
                view = "平视侧拍"
            self.view_badge.setText(f"{view} · 全向纠偏 {result['orientation_correction_deg']:+.1f}°"
                                    f" · 基线置信度 {result['baseline_confidence']}")
            color, background = WETTING_TIER_COLORS[result["wetting_grade"]]
            self.kpis["wetting"].detail_label.setStyleSheet(f"color: {color}; background: {background};")
        self.measurement_updated.emit(result)
        self._update_actions()

    def _show_sequence(self, result, source):
        self.last_sequence = result
        self._update_actions()
        self.sequence_panel.setVisible(result is not None)
        self.sequence_updated.emit(result)
        if result is None:
            self.sequence_table.set_frame(pd.DataFrame())
            return
        frames = result["frames"]
        k, delta = result["k_decay_s_inv"], result["delta_theta_30s"]
        rate = f"{k:.4f} s⁻¹" if k is not None else "帧数不足"
        change = f"{delta:.2f}°（{result['delta_theta_30s_source']}）" if delta is not None else "帧数不足"
        self.sequence_summary.setText(f"{source}\n{len(frames)} 帧 · k = {rate} · Δθ₃₀ₛ = {change}")
        if result.get("has_top_down_fallback"):
            self.sequence_summary.setText(f"{source}\n{len(frames)} 帧 · 含顶视铺展参考，未拟合接触角。")
            frames = frames.copy()
            cols = [key for key in frames if key.startswith("theta") or key == "spreading_factor"]
            frames.loc[frames["perspective_mode"] == "TOP_DOWN_FALLBACK", cols] = np.nan
        self.sequence_table.set_frame(frames, tier_column="wetting_grade", labels=SEQUENCE_LABELS)

        def draw(figure):
            axis = figure.add_subplot()
            elapsed = frames["t_s"] - frames["t_s"].iloc[0]
            for column, name, color in (
                ("theta_avg", "平均角 θavg", PRIMARY), ("theta_left", "左角 θL", "#4F46A5"),
                ("theta_right", "右角 θR", ACCENT),
            ):
                axis.plot(elapsed, frames[column], "o-", markersize=3, color=color, label=name)
            if k is not None:
                times = np.linspace(0, elapsed.iloc[-1], 150)
                lower, upper = result["theta_inf_deg"], result["theta_0_deg"]
                axis.plot(times, lower + (upper - lower) * np.exp(-k * times), "--", color="#183535",
                          label="指数衰减拟合")
            axis.set(xlabel="经过时间 (s)", ylabel="接触角 (°)")
            axis.grid(alpha=.18)
            axis.legend(frameon=False)

        self.sequence_canvas.clear_and_draw(draw)

    def set_dataset_context(self, frame, meta):
        """用当前配方模式生成回写表单，并保留同案例的输入。"""
        same_case = self._meta is not None and self._meta["key"] == meta["key"]
        previous = self._feature_values() if same_case else {}
        self._frame, self._meta = frame, meta
        self.dataset_note.setText(f"{meta['name']} · {len(frame)} 组试验。未录入的目标由引擎估算并标明来源。")
        while self.feature_form.rowCount():
            self.feature_form.removeRow(0)
        self.feature_inputs = {}
        for spec in meta["feature_specs"]:
            name = spec["name"]
            if spec["type"] == "categorical":
                control = compact_combo()
                for option in spec["choices"]:
                    control.addItem(adjuvant_label(option), option)
                default = next((option for option in spec["choices"] if not is_high_risk_adjuvant(option)),
                               spec["choices"][0])
                index = control.findData(previous.get(name, default))
                control.setCurrentIndex(max(0, index))
            else:
                low, high = spec["low"], spec["high"]
                value = previous.get(name, float(frame[name].median()) if len(frame) else (low + high) / 2)
                control = decimal_input(value, minimum=low, maximum=high, decimals=8, step=(high - low) / 100 or 1)
            self.feature_inputs[name] = control
            self.feature_form.addRow(meta["field_labels"][name], control)
        primary = meta["primary_retention_col"]
        self.retention_check.setText(f"录入实测{meta['field_labels'][primary]}")
        self.retention_spin.setMaximum(100 if primary.endswith("_pct") else 1_000_000_000)
        if not same_case:
            self.retention_check.setChecked(False)
            self.retention_spin.setValue(0)
            self.append_status.clear()
        self._update_actions()

    def _feature_values(self):
        return {
            name: control.currentData() if isinstance(control, QComboBox) else control.value()
            for name, control in self.feature_inputs.items()
        }

    def append_sample(self):
        """写入实测接触角并发出新的配方表。"""
        if self.last_measurement is None or self._frame is None or self.runner.busy:
            self.append_status.setText("请先完成液滴测量并选择配方数据。")
            return False
        if not self._can_append_angle():
            self.append_status.setText("顶视图或大俯角铺展参考无法写回接触角。")
            return False
        retention = self.retention_spin.value() if self.retention_check.isChecked() else None
        try:
            updated = append_measured_sample(
                self._frame, self._meta, self._feature_values(), self.last_measurement["theta_avg"],
                retention_or_stability=retention, perspective_mode=self.last_measurement.get("perspective_mode"),
            )
        except ValueError as error:
            self.append_status.setText(str(error))
            return False
        self._frame = updated
        self.sample_appended.emit(updated)
        self.append_status.setText(f"已追加试验 #{updated['run_id'].iat[-1]} · 当前 {len(updated)} 组试验。")
        return True

    def export_annotated_to_path(self, path):
        """将全分辨率拟合标注图写入 PNG。"""
        if self.annotated_image is None:
            raise ValueError("请先完成液滴接触角测量。")
        return write_image_png(path, self.annotated_image)

    def export_html_to_path(self, path):
        """从当前测量与动态序列生成独立离线 HTML。"""
        if self.last_measurement is None:
            raise ValueError("请先完成液滴接触角测量。")
        sequence = self.last_sequence["frames"] if self.last_sequence is not None else None
        notes = self._source if sequence is None else self.sequence_summary.text()
        destination = Path(path)
        destination.write_text(export_wetting_report_html(self.last_measurement, sequence_df=sequence, notes=notes),
                               encoding="utf-8")
        return destination

    def prepare_close(self):
        """停止外部采集事件，允许当前任务完成并回收。"""
        self._closing = True
        self._recalculate_timer.stop()
        self.stop_folder_watch()
