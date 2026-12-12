"""使用实际 Qt 画布及 Stage 1 引擎的桌面端到端测试。"""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
import sys
from threading import Event, Thread
from time import monotonic
from unittest.mock import Mock

import cv2
import numpy as np
from openpyxl import load_workbook
import pandas as pd
from PIL import Image
import pytest
from PySide6.QtCore import QEventLoop, QThread, QTimer, Qt
from PySide6.QtGui import QColor, QFontInfo, QRawFont
from PySide6.QtWidgets import QApplication, QDialog, QFileDialog, QLabel, QLineEdit, QMessageBox, QPlainTextEdit

from agent.config_store import AgentConfigStore
from agent.models import AgentConfig, ApiProtocol
from agent.tools import AgentTools
from core.benchmark import STRATEGIES, field_reduction_ledger
from core.contact_angle import (
    generate_oblique_droplet_target, generate_synthetic_droplet_target, read_image_bgr, write_image_png,
)
from core.formulation_db import ADJUVANT_CATEGORIES, ECO_TIERS, is_high_risk_adjuvant
import desktop_app
from ui.main_window import LeafDropMainWindow
from ui.tab_agent import AgentSettingsDialog, PROMPTS
from ui.tab_benchmark import PARETO_PROJECTION
from ui.widgets import AsyncTaskRunner, Collapsible
from ui.theme import ECO_TIER_COLORS


@pytest.fixture(scope="module")
def qt_app():
    """创建该进程共享的 offscreen Qt 应用。"""
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    app = QApplication.instance() or QApplication(["leafdrop-tests"])
    app.setQuitOnLastWindowClosed(False)
    return app


@pytest.fixture
def window(qt_app, workspace_tmp):
    """启动实际窗口，并在每个测试后回收所有工作线程。"""
    desktop = LeafDropMainWindow(config_store=AgentConfigStore(workspace_tmp / 'config.json'))
    desktop.show()
    try:
        assert desktop.wait_for_background_tasks(45000)
        assert desktop.vision_tab.last_measurement is not None
        yield desktop
    finally:
        desktop.close()
        assert desktop.wait_for_background_tasks(45000)
        qt_app.processEvents()
        assert not desktop.isVisible()


def _eventually(condition, message):
    if not condition():
        loop = QEventLoop()
        poll = QTimer(interval=30)
        deadline = QTimer(interval=12000, singleShot=True)

        def check():
            if condition():
                loop.quit()

        poll.timeout.connect(check)
        deadline.timeout.connect(loop.quit)
        poll.start()
        deadline.start()
        loop.exec()
    assert condition(), message


def _optimize(window, *, size=2):
    tab = window.optimizer_tab
    window.tabs.setCurrentWidget(tab)
    tab.goal_boxes["eco_cost_index"].setChecked(True)
    tab.batch_size.setValue(size)
    tab.run_button.click()
    assert window.wait_for_background_tasks(45000)
    assert tab.last_run is not None, tab.error_label.text()
    return tab.last_run


def _calibrate(window):
    tab = window.calibration_tab
    window.tabs.setCurrentWidget(tab)
    tab.run_target_button.click()
    assert window.wait_for_background_tasks(45000)
    assert tab.target_result is not None, tab.target_status.text()
    return tab.target_result


def _verify_png(source):
    with Image.open(source) as image:
        assert image.format == "PNG" and min(image.size) >= 1200
        assert image.info["dpi"] == pytest.approx((300, 300), abs=.1)
        metadata = dict(image.info)
        image.verify()
    return metadata


def test_window_menus_dataset_modes_and_thread_cleanup(window, qt_app, workspace_tmp):
    """验证窗口、菜单对话框、导入模式及工作线程结束后自动关闭。"""
    assert window.windowTitle() == "LeafDrop AI"
    assert QFontInfo(window.sample_count.font()).family()
    assert QRawFont.fromFont(window.sample_count.font()).supportsCharacter("叶")
    assert window.tabs.count() == 6 and window.case_combo.count() == 4
    assert [action.text() for action in window.menuBar().actions()] == ["文件", "功能模块", "帮助"]
    assert window.tabs.tabText(5) == "AI 助手" and len(window.module_actions) == 6
    for index, action in enumerate(window.module_actions, start=1):
        assert action.shortcut().toString() == f"Ctrl+{index}"
        action.trigger()
        assert window.tabs.currentIndex() == index - 1

    captured = []

    def read_dialog():
        dialog = qt_app.activeModalWidget()
        if isinstance(dialog, QDialog):
            content = dialog.findChild(QPlainTextEdit)
            captured.append((dialog.windowTitle(), content.toPlainText() if content else dialog.text()))
            dialog.accept()

    for action in window.menuBar().actions()[-1].menu().actions():
        QTimer.singleShot(0, read_dialog)
        action.trigger()
    assert [title for title, _ in captured] == ["核心算法公式", "便携硬件改装与 SOP", "关于 LeafDrop AI"]
    assert "EHVI-MC" in captured[0][1] and "50–150 元" in captured[1][1]
    assert "360°" in captured[0][1] and "cos β = cos θ cos α" in captured[0][1]
    assert "4°–32°" in captured[1][1] and "30 秒" in captured[1][1]
    assert "LeafDrop AI v1.6.0" in captured[2][1]
    assert {"streamlit", "plotly", "PySide6.QtWebEngineWidgets"}.isdisjoint(sys.modules)

    window.case_combo.setCurrentIndex(window.case_combo.findData("apple_leaf_microcapsule"))
    assert "wall_material" in window.vision_tab.feature_inputs
    assert "encapsulation_eff_pct" in window.optimizer_tab.goal_boxes
    path = workspace_tmp / "微囊案例模板.xlsx"
    window.export_template_to_path(path)
    window.import_dataset_from_path(path)
    assert len(window.dataset_df) == 3 and "导入" in window.disclaimer.text()
    window.restore_button.click()
    assert len(window.dataset_df) == 30
    window.case_combo.setCurrentIndex(window.case_combo.findData("botanical_ew_formulation"))
    assert "ph_value" in window.vision_tab.feature_inputs and len(window.optimizer_tab.history) == 28

    window.calibration_tab.run_target_button.click()
    assert window.calibration_tab.runner.busy
    assert not window.close()
    assert window.isVisible() and not window.centralWidget().isEnabled()
    assert "等待后台任务" in window.statusBar().currentMessage()
    assert window.wait_for_background_tasks(45000)
    _eventually(lambda: not window.isVisible(), "最后一个线程回收后窗口没有自动关闭")


def test_vision_examples_adjustments_exports_and_folder_watch(window, workspace_tmp):
    """驱动视觉示例、实时参数联动、视频和真实文件落盘。"""
    tab = window.vision_tab
    before = tab.last_measurement
    assert before["theta_avg"] == pytest.approx(108, abs=.3)
    assert tab.original_preview.has_image and tab.annotated_preview.has_image
    preview = tab.annotated_preview.image_label
    assert preview.pixmap().devicePixelRatio() == preview.devicePixelRatioF()
    original = before["original_bgr"].copy()
    tab.y_offset_slider.setValue(1)
    tab.tilt_offset_spin.setValue(.4)
    assert tab.y_offset_spin.value() == 1 and tab.tilt_offset_slider.value() == 4
    _eventually(lambda: tab.last_measurement is not before, "参数变化没有触发重算")
    assert window.wait_for_background_tasks(45000)
    current = tab.last_measurement
    assert current is not None, tab.error_label.text()
    assert current["baseline_tilt_deg"] == pytest.approx(before["baseline_tilt_deg"] + .4)
    assert current["baseline_y_px"] == pytest.approx(before["baseline_y_px"] + 1)
    np.testing.assert_array_equal(current["original_bgr"], original)
    tab.recalculate_button.click()
    assert window.wait_for_background_tasks(45000)
    assert tab.last_measurement is not current

    tab.demo_combo.setCurrentIndex(tab.demo_combo.findData("dynamic_spreading"))
    tab.demo_button.click()
    assert window.wait_for_background_tasks(45000)
    sequence = tab.last_sequence
    assert sequence is not None and tab.sequence_table.rowCount() == 8, tab.error_label.text()
    assert sequence["k_decay_s_inv"] == pytest.approx(.102, abs=.01)
    assert sequence["delta_theta_30s"] > 50 and "实测" in sequence["delta_theta_30s_source"]
    assert len(tab.sequence_canvas.figure.axes[0].lines) == 4
    png, report = workspace_tmp / "液滴标注.png", workspace_tmp / "铺展报告.html"
    tab.export_annotated_to_path(png)
    tab.export_html_to_path(report)
    np.testing.assert_array_equal(read_image_bgr(png), tab.annotated_image)
    html = report.read_text(encoding="utf-8")
    assert "动态润湿" in html and html.count("data:image/png;base64,") == 2

    folder = workspace_tmp / "手机相机落盘"
    folder.mkdir()
    assert tab.start_folder_watch(folder)
    assert tab.watch_button.text() == "停止文件夹监控"
    first = folder / "液滴01.png"
    first.write_bytes(b"partial")
    first_image = generate_synthetic_droplet_target(75)
    QTimer.singleShot(350, lambda: write_image_png(first, first_image))
    _eventually(
        lambda: tab.last_measurement is not None and abs(tab.last_measurement["theta_avg"] - 75) < .3,
        tab.status.text(),
    )
    second = folder / "液滴02.png"
    write_image_png(second, generate_synthetic_droplet_target(51))
    _eventually(lambda: tab.sequence_table.rowCount() == 2, "文件夹监控没有追加第二帧")
    assert tab.last_measurement["theta_avg"] == pytest.approx(51, abs=.3)
    assert tab.last_sequence["frames"]["t_s"].is_monotonic_increasing
    tab.watch_button.click()
    assert tab.watch_button.text() == "开启文件夹监控"
    assert tab.analyze_folder(folder)
    assert window.wait_for_background_tasks(45000)
    assert "每帧间隔 1 s" in tab.sequence_summary.text()

    video = workspace_tmp / "spreading.avi"
    size = (320, 240)
    writer = cv2.VideoWriter(os.path.relpath(video), cv2.VideoWriter_fourcc(*"MJPG"), 6, size)
    assert writer.isOpened()
    try:
        for angle in np.linspace(96, 45, 12):
            writer.write(generate_synthetic_droplet_target(angle, size=size))
    finally:
        writer.release()
    assert tab.analyze_video_file(video)
    assert window.wait_for_background_tasks(45000)
    assert tab.sequence_table.rowCount() == 4, tab.error_label.text()
    assert tab.last_sequence["frames"]["t_s"].tolist() == pytest.approx([0, .5, 1, 1.5])


def test_measurement_writeback_runs_three_objective_optimizer(window, workspace_tmp):
    """将真实测角追加到历史表，再用变更后的数据训练三目标模型。"""
    tab, optimizer = window.vision_tab, window.optimizer_tab
    original_size = len(window.dataset_df)
    tab.retention_spin.setValue(1.37)
    tab.retention_check.setChecked(True)
    tab.append_button.click()
    frame = window.dataset_df
    assert len(frame) == original_size + 1 == optimizer.history_table.rowCount()
    assert optimizer.history is frame
    assert frame.iloc[-1]["contact_angle_deg"] == tab.last_measurement["theta_avg"]
    assert frame.iloc[-1]["retention_mg_cm2"] == pytest.approx(1.37)
    assert "实测接触角" in frame.iloc[-1]["measurement_source"]

    run = _optimize(window)
    assert run.history is frame and run.pareto_mask.shape == (len(frame),)
    assert optimizer.recommendation_table.rowCount() == 2
    assert "pred_std_eco_cost_index" in optimizer.recommendation_table.frame
    assert not run.recommendations["adjuvant_type"].map(is_high_risk_adjuvant).any()
    assert any("AI 推荐" in text for text in optimizer.pareto_canvas.figure.axes[0].get_legend_handles_labels()[1])
    optimizer.surface_target.setCurrentIndex(optimizer.surface_target.findData("eco_cost_index"))
    assert window.wait_for_background_tasks(45000)
    assert optimizer.surface_canvas.figure.axes[0].name == "3d"
    assert optimizer.surface_canvas.figure.axes[0].get_zlabel() == "生态成本指数"
    assert len(optimizer.importance_canvas.figure.axes[0].patches) == len(window.dataset_meta["feature_cols"])
    csv, excel = workspace_tmp / "推荐.csv", workspace_tmp / "推荐.xlsx"
    optimizer.export_csv_to_path(csv)
    optimizer.export_excel_to_path(excel)
    assert pd.read_csv(csv).shape[0] == 2
    book = load_workbook(excel)
    try:
        assert book["AI处方建议"].max_row == 3 and book["历史配方表"].max_row == len(frame) + 1
    finally:
        book.close()


def test_publication_reuses_pareto_projection_and_recommendations(window):
    """验证三目标 PNG 使用同一掩码、同一推荐表及实际图题。"""
    run = _optimize(window)
    tab = window.benchmark_tab
    window.tabs.setCurrentWidget(tab)
    tab.figures_button.click()
    assert window.wait_for_background_tasks(45000)
    assert tab.optimization is run
    assert tab.figure_inputs["history_df"] is run.history
    assert tab.figure_inputs["pareto_mask"] is run.pareto_mask
    assert tab.figure_inputs["recommendations_df"] is run.recommendations
    assert tab.figure_inputs["pareto_subtitle"] == PARETO_PROJECTION
    info = _verify_png(BytesIO(tab.generated_figures["pareto_front.png"]))
    assert PARETO_PROJECTION in info["Title"]
    assert tab.figure_previews["pareto_front.png"].has_image


def test_adjuvant_filter_replacement_and_badges(window):
    """验证有机硅筛选、NP-10 对照替换和真实表格色标。"""
    tab = window.adjuvant_tab
    window.tabs.setCurrentWidget(tab)
    tab.crop_combo.setCurrentIndex(tab.crop_combo.findData("rice_leaf_microstructure"))
    tab.category_combo.setCurrentIndex(tab.category_combo.findData(ADJUVANT_CATEGORIES[0]))
    tab.top_k_spin.setValue(15)
    before = tab.recommendations["key"].tolist()
    assert "trisiloxane_silwet" in before
    tab.allow_silicone_check.setChecked(False)
    assert "trisiloxane_silwet" not in tab.recommendations["key"].tolist()
    tab.crop_combo.setCurrentIndex(tab.crop_combo.findData("wheat_wax"))
    tab.replace_combo.setCurrentIndex(tab.replace_combo.findData("np_10"))
    assert not tab.recommendations.empty and "eco_score_reduction" in tab.recommendations
    assert not tab.recommendations["eco_toxicity_tier"].eq(ECO_TIERS[-1]).any()
    assert tab.replace_combo.count() == 33 and tab.catalog_table.rowCount() == 32
    for table in (tab.recommendation_table, tab.catalog_table):
        index = table.frame.columns.get_loc("eco_toxicity_tier")
        item = table.item(0, index)
        foreground, background = ECO_TIER_COLORS[item.text()]
        assert item.foreground().color() == QColor(foreground)
        assert item.background().color() == QColor(background)
    axis = tab.canvas.figure.axes[0]
    assert len(axis.patches) == 1 and len(axis.texts) >= 6


def test_benchmark_ledger_comprehensive_excel_and_four_pngs(window, workspace_tmp):
    """运行四策略并导出含光学、寻优、减施账本的完整数据。"""
    _optimize(window)
    _calibrate(window)
    tab = window.benchmark_tab
    window.tabs.setCurrentWidget(tab)
    tab.n_budget.setValue(7)
    tab.n_seeds.setValue(2)
    tab.run_button.click()
    assert window.wait_for_background_tasks(45000)
    result = tab.benchmark_result
    assert result is not None and list(result["curves"]) == list(STRATEGIES), tab.status.text()
    assert tab.summary_table.rowCount() == 4 and len(tab.benchmark_canvas.figure.axes) == 2
    target_line = tab.benchmark_canvas.figure.axes[0].lines[-1]
    assert target_line.get_ydata() == pytest.approx([result["target_hypervolume"]] * 2)
    for seed, traces in result["traces"].items():
        for trace in traces.values():
            assert trace[:4] == result["initial_indices"][seed] and len(set(trace)) == 7
    sorted_history = tab.history["retention_mg_cm2"]
    assert sorted_history.iloc[tab.optimized_run.currentData()] == sorted_history.max()
    assert (sorted_history - sorted_history.median()).abs().iloc[tab.baseline_run.currentData()] == (
        sorted_history - sorted_history.median()
    ).abs().min()
    tab.area_mu.setValue(12345)
    tab.optimized_retention_pct.setValue(60)
    expected = field_reduction_ledger(12345, 4, 30, 32, 60, 180, 2.5, 3.2)
    assert tab.ledger_result == expected
    assert tab.ledger_table.rowCount() == len(expected) - 1

    tab.figures_button.click()
    assert window.wait_for_background_tasks(45000)
    paths = tab.save_figures_to_folder(workspace_tmp)
    assert {path.name for path in paths} == {
        "droplet_fitting.png", "calibration_error.png", "pareto_front.png", "benchmark_convergence.png",
    }
    for path in paths:
        _verify_png(path)
    excel = workspace_tmp / "综合科研报告.xlsx"
    tab.export_summary_to_path(excel)
    book = load_workbook(excel, data_only=True)
    try:
        assert set(book.sheetnames) == {
            "视觉测角台账", "几何靶标标定", "实体对比标定", "AI处方建议", "历史配方表", "回测配方池",
            "数据来源", "回测曲线", "回测汇总", "回测轨迹", "田间减施账本", "绿色助剂库",
        }
        assert book["几何靶标标定"].max_row == 16 and book["实体对比标定"].max_row == 7
        ledger = dict(list(book["田间减施账本"].values)[1:])
        assert ledger["总年净收益 (万元)"] == pytest.approx(expected["total_annual_net_savings_wan"])
    finally:
        book.close()


def test_calibration_layers_live_pair_edit_and_exports(window, workspace_tmp):
    """验证目标精度、实体配对统计、图形刷新和两种报告。"""
    target, tab = _calibrate(window), window.calibration_tab
    assert target["passed"] is True and target["mae_deg"] < 1.0
    assert tab.target_table.rowCount() == 15 and len(tab.target_canvas.figure.axes[0].lines) == 4
    before = tab.physical_summary.copy()
    tab.physical_table.item(0, 2).setText("30.4")
    edited = tab.physical_summary
    assert edited["n_pairs"] == 6 and edited["mae_deg"] > before["mae_deg"]
    assert edited["bias_deg"] - before["bias_deg"] == pytest.approx((30.4 - 28.7) / 6)
    result = tab.physical_canvas.figure.axes[1]
    assert "Bland–Altman" in result.get_title()
    assert result.lines[0].get_ydata() == pytest.approx([edited["bias_deg"]] * 2)
    assert result.lines[2].get_ydata() == pytest.approx([edited["loa_upper_deg"]] * 2)
    tab.add_physical_row()
    assert tab.physical_table.rowCount() == 7 and tab.physical_summary["n_pairs"] == 6
    tab.physical_table.selectRow(6)
    tab.delete_physical_rows()
    assert tab.physical_table.rowCount() == 6

    html, excel = workspace_tmp / "光学标定报告.html", workspace_tmp / "光学标定数据.xlsx"
    tab.export_html_to_path(html)
    tab.export_excel_to_path(excel)
    content = html.read_text(encoding="utf-8")
    assert "Bland-Altman" in content and "30.4" in content and content.count("data:image/png;base64,") == 3
    book = load_workbook(excel, data_only=True)
    try:
        assert book.sheetnames == ["几何靶标标定", "实体对比标定"]
        assert book["实体对比标定"]["C2"].value == 30.4
    finally:
        book.close()
    tab.restore_physical_examples()
    assert tab.physical_summary == before


def test_vision_orientation_pitch_and_mixed_sequence(window, workspace_tmp):
    tab = window.vision_tab
    assert tab.demo_combo.count() == 4 and tab._parameters()["camera_pitch_deg"] is None
    assert not tab.advanced_panel.toggle.isChecked() and tab.advanced_panel.content.isHidden()
    tab.demo_combo.setCurrentIndex(tab.demo_combo.findData("tilted_auto_level"))
    assert "35°" in tab.demo_combo.toolTip()
    tab.demo_button.click()
    assert window.wait_for_background_tasks()
    measured = tab.last_measurement
    assert abs(measured["orientation_correction_deg"]) == pytest.approx(35, abs=1)
    assert measured["theta_avg"] == pytest.approx(76, abs=2)
    assert "基线置信度" in tab.view_badge.text() and tab.append_button.isEnabled()
    tab.advanced_panel.toggle.click()
    assert tab.y_offset_spin.isVisible() and tab.tilt_offset_spin.isVisible()

    image = generate_oblique_droplet_target(50, 24, 35)
    assert tab.load_measurement_input(image, fit_settings={"camera_pitch_deg": 24.0})
    assert window.wait_for_background_tasks()
    assert tab._parameters()["camera_pitch_deg"] == 24
    assert "表观" in tab.view_badge.text() and "校正" in tab.view_badge.text()
    assert tab.last_measurement["theta_avg"] == pytest.approx(50, abs=1)
    tab.pitch_spin.setValue(90)
    tab.recalculate_button.click()
    assert window.wait_for_background_tasks()
    assert window.workspace.snapshot().top_down and "无接触角" in tab.view_badge.text()
    assert not tab.append_button.isEnabled() and "不能写回" in tab.append_status.text()
    assert not tab.append_sample()

    spot = np.full((300, 400, 3), 242, np.uint8)
    cv2.ellipse(spot, (210, 140), (80, 40), 27, 0, 360, (15, 15, 15), -1)
    write_image_png(workspace_tmp / "01.png", spot)
    write_image_png(workspace_tmp / "02.png", generate_synthetic_droplet_target(80))
    tab.apply_fit_settings(camera_pitch_deg=None)
    assert tab.analyze_folder(workspace_tmp) and window.wait_for_background_tasks()
    assert tab.last_measurement["can_append_angle"] and tab.last_sequence["has_top_down_fallback"]
    assert not tab.append_button.isEnabled() and "顶视" in tab.append_status.text()
    assert tab.recalculate() and window.wait_for_background_tasks()
    assert tab.last_sequence is None and tab.append_button.isEnabled()


@pytest.fixture
def agent_service():
    """仅在回环地址提供模型协议应答，阻塞请求等待客户端断开。"""
    entered, disconnected = Event(), Event()
    requests = []
    key = "ui-fake+secret"
    wheat = "wheat_wax_nanoemulsion"

    def call(name, args):
        return dict(id=name, type="function", function=dict(name=name, arguments=json.dumps(args)))

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            requests.append(body)
            last = body["messages"][-1]
            if last["content"] == "等待" or self.path.startswith("/wait/"):
                self.send_response(200)
                self.send_header("Content-Length", "1024")
                self.end_headers()
                entered.set()
                self.connection.settimeout(8)
                if not self.connection.recv(1):
                    disconnected.set()
                return
            if last["role"] == "tool":
                reply = dict(content="<b>处理结果</b> " + key)
            elif last["content"] == "OK?":
                reply = dict(content="OK")
            elif last["content"] == "示例":
                reply = dict(tool_calls=[call("request_refit_measurement", {"demo": "tilted_auto_level"})])
            else:
                rates = (47.5, 65) if last["content"] != "拒绝修改" else (50, 70)
                updates = [dict(operation="update", run_id=i, objectives=dict(field_retention_pct=v))
                           for i, v in enumerate(rates, 1)]
                reply = dict(content=None, tool_calls=[
                    call("query_formulation_data", {"limit": 2}),
                    call("request_edit_trials", dict(case_key=wheat, changes=updates)),
                ])
            payload = json.dumps({"choices": [{"message": reply}]}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = Thread(target=server.serve_forever, kwargs={"poll_interval": .02}, daemon=True)
    thread.start()
    try:
        config = AgentConfig(preset_id="custom", api_key=key, base_url=f"http://127.0.0.1:{server.server_port}/v1",
                             model="test-model", allow_local_http=True)
        yield config, requests, entered, disconnected
    finally:
        server.shutdown()
        server.server_close()
        thread.join(2)


def test_agent_dpapi_real_http_confirm_reject_stop_and_export(qt_app, agent_service, workspace_tmp, monkeypatch):
    config, requests, entered, disconnected = agent_service
    store = AgentConfigStore(workspace_tmp / "settings.json")
    store.save(config)
    assert config.api_key not in store.config_path.read_text(encoding="utf-8")
    window = LeafDropMainWindow(load_demo=False, config_store=store)
    window.show()
    tab = window.agent_tab
    try:
        window.module_actions[5].trigger()
        assert tab.isVisible() and tab.config == config
        for item, (_, prompt) in zip(tab.quick_buttons, PROMPTS, strict=True):
            item.click()
            assert tab.input.toPlainText() == prompt

        tab.input.setPlainText("批量修订 " + config.api_key)
        tab.send_button.click()
        assert window.wait_for_background_tasks()
        assert tab.confirmation_card.isVisible() and not tab.input.isEnabled(), tab.status.text()
        assert "47.5" in tab.confirm_summary.toPlainText() and "#2" in tab.confirm_summary.toPlainText()
        assert "field_retention_pct" not in window.dataset_df
        tab.approve_button.click()
        assert not tab.input.isEnabled() and window.wait_for_background_tasks()
        assert tab.input.isEnabled() and not tab.confirmation_card.isVisible()
        assert window.dataset_df.field_retention_pct.iloc[:2].tolist() == [47.5, 65]
        assert window.dataset_df is window.optimizer_tab.history_table.frame is window.benchmark_tab.history
        assert window.vision_tab._frame is window.dataset_df
        assert window.benchmark_tab.baseline_retention_pct.value() == 47.5
        assert window.benchmark_tab.optimized_retention_pct.value() == 65
        assert json.loads(requests[-1]["messages"][-2]["content"])["total_count"] == 32
        assert json.loads(requests[-1]["messages"][-1]["content"])["affected_ids"] == [1, 2]
        trace = tab.findChild(Collapsible)
        assert "2 步" in trace.toggle.text() and not trace.toggle.isChecked()
        trace.toggle.click()
        assert "request_edit_trials" in trace.content.text() and "ms" in trace.content.text()
        assert any("<b>" in item.text() and item.textFormat() == Qt.TextFormat.PlainText
                   for item in tab.findChildren(QLabel))
        assert all(config.api_key not in item.text() for item in tab.findChildren(QLabel))
        assert config.api_key not in json.dumps(requests)
        path = workspace_tmp / "纪要"
        monkeypatch.setattr(QFileDialog, "getSaveFileName", lambda *args: (str(path), ""))
        tab.export_button.click()
        summary = path.with_suffix(".md").read_text(encoding="utf-8")
        assert "处理结果" in summary and "***" in summary and config.api_key not in summary

        tab.input.setPlainText("拒绝修改")
        tab.send_button.click()
        assert window.wait_for_background_tasks() and tab.pending
        tab.reject_button.click()
        assert window.wait_for_background_tasks()
        assert len(requests[-1]["tools"]) == 7
        assert json.loads(requests[-1]["messages"][-1]["content"])["status"] == "rejected_by_user"
        assert window.dataset_df.field_retention_pct.iat[0] == 47.5

        tab.input.setPlainText("示例")
        tab.send_button.click()
        assert window.wait_for_background_tasks() and tab.pending
        tab.stop_button.click()
        assert window.workspace.snapshot().measurement is None and tab.input.isEnabled()
        tab.input.setPlainText("示例")
        tab.send_button.click()
        assert window.wait_for_background_tasks() and tab.pending
        tab.approve_button.click()
        assert window.wait_for_background_tasks()
        assert window.workspace.snapshot().measurement["theta_avg"] == pytest.approx(76, abs=2)
        assert window.vision_tab.demo_combo.currentData() == "tilted_auto_level"

        tab.input.setPlainText("等待")
        tab.send_button.click()
        _eventually(entered.is_set, "模型未收到请求")
        start = monotonic()
        tab.stop_button.click()
        assert window.wait_for_background_tasks(2500) and monotonic() - start < 2.5
        assert disconnected.wait(1) and "已停止" in tab.status.text()
        tab.clear_button.click()
        assert not tab.messages and tab.flow.count() == 1
    finally:
        window.close()
        assert window.wait_for_background_tasks(3000)
        qt_app.processEvents()
        assert not window.isVisible() and not any(r.busy for r in window._runners)


def test_agent_settings_and_close_active_http(window, agent_service, qt_app):
    config, requests, entered, disconnected = agent_service
    tab = window.agent_tab
    tab.config = config
    dialog = AgentSettingsDialog(tab)
    dialog.show()
    assert dialog.preset_combo.count() == 9 and dialog.step_combo.count() == 3
    assert dialog.key_edit.echoMode() == QLineEdit.EchoMode.Password
    dialog.visibility_button.click()
    assert dialog.key_edit.echoMode() == QLineEdit.EchoMode.Normal
    dialog.test_button.click()
    assert window.wait_for_background_tasks() and "连接成功" in dialog.status.text()
    assert requests and "tools" not in requests[0]
    dialog.preset_combo.setCurrentIndex(dialog.preset_combo.findData("gemini"))
    assert dialog.protocol_combo.currentData() == ApiProtocol.GEMINI_NATIVE and not dialog.key_edit.text()
    dialog.preset_combo.setCurrentIndex(dialog.preset_combo.findData("ollama"))
    assert dialog.local_http.isChecked() and "127.0.0.1" in dialog.url_edit.text()
    dialog.read_only.setChecked(True)
    dialog.save_button.click()
    assert tab.store.load().read_only and dialog.result() == QDialog.DialogCode.Accepted
    tab.input.setPlainText("等待")
    tab.send_button.click()
    _eventually(entered.is_set, "模型未收到请求")
    window.close()
    assert window.wait_for_background_tasks(2500)
    qt_app.processEvents()
    assert disconnected.wait(1) and not window.isVisible()


def test_agent_cancel_connection_test_and_refuse_plaintext(window, agent_service, qt_app, monkeypatch):
    config, _, entered, disconnected = agent_service
    tab = window.agent_tab
    tab.config = config
    store = tab.store
    store.save(config)
    previous = store.config_path.read_bytes()
    dialog = AgentSettingsDialog(tab)
    dialog.show()
    dialog.url_edit.setText(config.base_url.replace("/v1", "/wait"))
    dialog.test_button.click()
    _eventually(entered.is_set, "连接测试未启动")
    assert not dialog.save_button.isEnabled()
    dialog.test_button.click()
    assert window.wait_for_background_tasks(2500) and disconnected.wait(1)
    assert "已取消" in dialog.status.text() and dialog.save_button.isEnabled()

    errors = []

    def inspect_error():
        alert = qt_app.activeModalWidget()
        if isinstance(alert, QMessageBox):
            errors.append(alert.text())
            alert.accept()

    monkeypatch.setattr(store, "_encrypt", lambda plain: plain)
    QTimer.singleShot(0, inspect_error)
    dialog.save_button.click()
    assert errors and "DPAPI" in errors[0] and config.api_key not in errors[0]
    assert store.config_path.read_bytes() == previous and dialog.isVisible()
    dialog.reject()


def _worker_result(window, task):
    results, errors = [], []
    runner = AsyncTaskRunner(window)
    runner.succeeded.connect(results.append)
    runner.failed.connect(errors.append)
    assert runner.start(task) and runner.wait_all(45000)
    assert not errors, errors
    return results[0]


def test_workspace_worker_computations_and_manual_updates(window):
    port = window.workspace
    initial = port.snapshot()
    assert initial is port.snapshot()

    def analyze():
        tools = AgentTools(port)
        tools.execute("run_bayesian_optimization", {"batch_size": 2, "manual_excluded": ["apg_0810"]})
        tools.execute("calculate_surface", dict(x="adjuvant_pct", y="oil_phase_pct", target="contact_angle_deg"))
        tools.execute("run_strategy_backtest", dict(n_budget=5, n_seeds=1))
        tools.execute("calculate_field_ledger", dict(baseline_retention_pct=42.5, optimized_retention_pct=68))
        tools.execute("set_adjuvant_filters", dict(keyword="APG", replace_key="NP-10"))
        tools.execute("inspect_calibration", dict(run_geometric=True, fit_method="circle"))
        tools.execute("request_add_physical_pair", dict(surface="对照", reference_angle_deg=32, leafdrop_angle_deg=31))
        tools.resolve_confirmation(True)
        tools.execute("request_refit_measurement", dict(demo="dynamic_spreading", fit_method="ellipse"))
        tools.resolve_confirmation(True)
        return port.snapshot()

    state = _worker_result(window, analyze)
    assert state is port.snapshot() and state is not initial
    opt, bench = window.optimizer_tab, window.benchmark_tab
    assert state.model is opt.last_run.optimizer and opt.recommendation_table.rowCount() == 2
    assert bench.optimization is opt.last_run and opt.surface_canvas.figure.axes[0].name == "3d"
    assert opt.surface_x.currentData() == state.surface["x"]
    assert state.backtest is bench.benchmark_result and bench.summary_table.rowCount() == 4
    assert bench.n_budget.value() == 5 and bench.baseline_retention_pct.value() == 42.5
    assert window.adjuvant_tab.keyword.text() == "APG"
    assert window.adjuvant_tab.replace_combo.currentData() == "np_10"
    assert window.calibration_tab.method_combo.currentData() == "circle"
    assert window.calibration_tab.physical_table.rowCount() == 7
    assert len(state.sequence["frames"]) == window.vision_tab.sequence_table.rowCount() == 8
    assert state.sequence is bench.vision_sequence and state.measurement is bench.vision_result
    assert state.calibration is bench.calibration_result
    window.calibration_tab.physical_table.item(6, 2).setText("30")
    assert port.snapshot().physical_pairs[-1]["leafdrop_angle_deg"] == 30
    bench.area_mu.setValue(3456)
    assert port.snapshot().ledger["area_mu"] == 3456
    window.adjuvant_tab.allow_silicone_check.click()
    assert not port.snapshot().adjuvants["filters"]["allow_silicone"]
    with pytest.raises(ValueError, match="工作区已变化"):
        port.commit(state, physical_pairs=())
    assert window.calibration_tab.physical_table.rowCount() == 7
    for section in ("optimizer", "surface", "traces", "ledger", "adjuvants"):
        result = AgentTools(port).execute("read_analysis", dict(section=section, limit=1), read_only=True)
        json.dumps(result, allow_nan=False)


def test_workspace_import_export_pickers_and_case_retention(window, workspace_tmp, monkeypatch):
    port = window.workspace
    state = port.snapshot()
    key = state.active_case
    image = workspace_tmp / "用户自选.png"
    write_image_png(image, generate_synthetic_droplet_target(63))
    table = workspace_tmp / "用户自选.csv"
    frame = window.dataset_df.head(4).copy()
    frame["field_retention_pct"] = [None, 52.5, 72, None]
    frame.to_csv(table, index=False)
    video = workspace_tmp / "sequence.avi"
    writer = cv2.VideoWriter(os.path.relpath(video), cv2.VideoWriter_fourcc(*"MJPG"), 4, (320, 240))
    assert writer.isOpened()
    try:
        for angle in np.linspace(80, 56, 6):
            writer.write(generate_synthetic_droplet_target(angle, size=(320, 240)))
    finally:
        writer.release()
    destinations = []
    incoming = iter([image, video, table, workspace_tmp / "LeafDrop_配方数据.xlsx"])

    def pick(*args):
        assert QThread.currentThread() == window.thread()
        return str(next(incoming)), ""

    def save(parent, title, name, file_filter):
        assert QThread.currentThread() == window.thread()
        destinations.append(workspace_tmp / name)
        return str(destinations[-1]), ""

    monkeypatch.setattr(QFileDialog, "getOpenFileName", pick)
    monkeypatch.setattr(QFileDialog, "getSaveFileName", save)

    def operate():
        tools = AgentTools(port)
        replies = []
        for kind in ("IMAGE", "VIDEO", "CSV"):
            tools.execute("request_import", dict(kind=kind))
            replies.append(tools.resolve_confirmation(True))
        for kind in ("ANNOTATED_PNG", "WETTING_HTML", "DATA_XLSX", "CALIBRATION_CSV",
                     "COMPREHENSIVE_XLSX", "AGENT_MARKDOWN"):
            tools.execute("request_export", dict(kind=kind))
            replies.append(tools.resolve_confirmation(True))
        tools.execute("request_import", dict(kind="XLSX"))
        replies.append(tools.resolve_confirmation(True))
        return replies

    replies = _worker_result(window, operate)
    assert len(replies) == 10 and all(reply["status"] == "ok" for reply in replies)
    assert all(p.stat().st_size for p in destinations)
    assert "用户自选" not in json.dumps(replies, ensure_ascii=False)
    assert port.snapshot().sequence is window.benchmark_tab.vision_sequence
    assert len(window.dataset_df) == 4 and key in window.custom_cases
    assert window.benchmark_tab.baseline_retention_pct.value() == 52.5
    assert window.benchmark_tab.optimized_retention_pct.value() == 72
    assert window.vision_tab.append_sample()
    updated = window.dataset_df
    assert len(updated) == 5
    window.case_combo.setCurrentIndex(1)
    assert window.benchmark_tab.baseline_retention_pct.value() == 32
    assert window.benchmark_tab.optimized_retention_pct.value() == 64
    window.benchmark_tab.case_combo.setCurrentIndex(0)
    assert window.dataset_df is updated is window.optimizer_tab.history
    assert window.vision_tab._frame is updated is window.benchmark_tab.history
    current = port.snapshot()
    monkeypatch.setattr(QFileDialog, "getOpenFileName", lambda *args: ("", ""))
    monkeypatch.setattr(QFileDialog, "getSaveFileName", lambda *args: ("", ""))
    assert not port.import_file(current, "IMAGE", key) and not port.save_export(current, "DATA_XLSX")
    with pytest.raises(ValueError):
        port.import_file(current, str(image), key)
    assert current is port.snapshot()

    def switch_during_picker(*args):
        window.case_combo.setCurrentIndex(1)
        return str(image), ""

    monkeypatch.setattr(QFileDialog, "getOpenFileName", switch_during_picker)
    with pytest.raises(ValueError, match="工作区已变化"):
        port.import_file(current, "IMAGE", key)
    assert port.snapshot().measurement is current.measurement
    window.case_combo.setCurrentIndex(0)
    window.restore_button.click()
    assert key not in window.custom_cases and len(window.dataset_df) == 32


def test_close_while_worker_dispatch_is_pending(window, qt_app):
    entered = Event()
    port = window.workspace

    def pending():
        entered.set()
        return port.snapshot()

    assert window.agent_tab.runner.start(pending)
    assert entered.wait(2)
    window.close()
    assert window.wait_for_background_tasks(2500)
    qt_app.processEvents()
    assert not window.isVisible() and all(not runner.busy for runner in window._runners)


def test_desktop_main_smoke_test():
    """不预设 Qt 平台，通过独立进程离屏运行六个模块的七项检查，完成拍测雾滴功能的冒烟检查。"""
    env = os.environ.copy()
    env.pop("QT_QPA_PLATFORM", None)
    env["PYTHONIOENCODING"] = "utf-8"
    result = subprocess.run(
        [sys.executable, "desktop_app.py", "--smoke-test"],
        cwd=Path(__file__).resolve().parents[1],
        env=env,
        capture_output=True,
        encoding="utf-8",
        timeout=360,
    )
    assert result.returncode == 0, f"{result.stdout}\n{result.stderr}"
    assert "Qt platform: offscreen" in result.stdout
    for index in range(1, 8):
        assert f"PASS {index}/7" in result.stdout
    assert "7 passed, 0 failed" in result.stdout


@pytest.mark.parametrize(
    ("error", "tasks_finished", "message"),
    [
        (RuntimeError("示例失败"), True, "FAIL LeafDrop AI 冒烟检查：示例失败"),
        (None, False, "WARN LeafDrop AI 后台任务未在 30 秒内结束。"),
    ],
)
def test_desktop_main_reports_smoke_failure(monkeypatch, capsys, error, tasks_finished, message):
    app = Mock()
    application = Mock()
    application.instance.return_value = app
    desktop = Mock()
    desktop.wait_for_background_tasks.return_value = tasks_finished
    monkeypatch.setattr("PySide6.QtWidgets.QApplication", application)
    monkeypatch.setattr("ui.main_window.LeafDropMainWindow", Mock(return_value=desktop))
    monkeypatch.setattr(desktop_app, "_smoke_test", Mock(side_effect=error))

    assert desktop_app.main(["--smoke-test"]) == 1
    output = capsys.readouterr()
    assert message in output.err
    assert "7 passed, 0 failed" not in output.out
    desktop.close.assert_called_once_with()
    desktop.wait_for_background_tasks.assert_called_once_with(30000)
    app.processEvents.assert_called_once_with()
