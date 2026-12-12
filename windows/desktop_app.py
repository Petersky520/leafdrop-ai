"""LeafDrop AI 的原生桌面入口及可独立执行的端到端冒烟检查。"""

import argparse
import os
import sys

from agent.tools import AgentTools
from core.benchmark import STRATEGIES, field_reduction_ledger
from core.formulation_db import ECO_TIERS


def _smoke_test(window, pareto_projection):
    vision, optimizer, adjuvant, benchmark, calibration = (
        window.vision_tab, window.optimizer_tab, window.adjuvant_tab, window.benchmark_tab, window.calibration_tab,
    )

    def wait(section, status):
        assert window.wait_for_background_tasks(60000), f"{section}超时：{status.text()}"

    window.tabs.setCurrentWidget(vision)
    vision.demo_button.click()
    wait("示例测角", vision.status)
    reading = vision.last_measurement
    assert reading is not None, vision.error_label.text()
    assert abs(reading["theta_avg"] - 108) < 1, f"静态示例接触角异常：{reading['theta_avg']}"
    assert vision.original_preview.has_image and vision.annotated_preview.has_image, "液滴预览缺失"
    assert len(window.dataset_df) == 32, "内置案例如期包含 32 组试验"
    vision.append_button.click()
    assert len(window.dataset_df) == optimizer.history_table.rowCount() == 33, vision.append_status.text()
    assert optimizer.history is window.dataset_df, "历史表未同步同源数据"
    assert vision.load_demo("tilted_auto_level")
    wait("斜拍自动扶正", vision.status)
    tilted = vision.last_measurement
    assert tilted and abs(tilted["theta_avg"] - 76.0) < 2.0, vision.error_label.text()
    assert abs(abs(tilted["orientation_correction_deg"]) - 35) < 2
    print(f"PASS 1/7 视觉测角 · 35° 扶正后 {tilted['theta_avg']:.2f}°，静态示例 {reading['theta_avg']:.2f}°，原图与拟合预览有效，配方和历史表 32 → 33。")

    window.tabs.setCurrentWidget(optimizer)
    optimizer.goal_boxes["eco_cost_index"].setChecked(True)
    optimizer.batch_size.setValue(2)
    optimizer.run_button.click()
    wait("三目标寻优", optimizer.status)
    run = optimizer.last_run
    assert run is not None, optimizer.error_label.text()
    assert run.pareto_mask.shape == (33,) and run.pareto_mask.any(), "Pareto 掩码无效"
    assert len(run.recommendations) == optimizer.recommendation_table.rowCount() == 2, "推荐数不等于 2"
    assert "pred_std_eco_cost_index" in run.recommendations, "缺少生态成本的预测标准差"
    print(f"PASS 2/7 三目标寻优，{run.pareto_mask.sum()} 个历史 Pareto 点，2 条推荐含生态成本标准差。")

    window.tabs.setCurrentWidget(adjuvant)
    adjuvant.crop_combo.setCurrentIndex(adjuvant.crop_combo.findData("wheat_wax"))
    adjuvant.replace_combo.setCurrentIndex(adjuvant.replace_combo.findData("np_10"))
    assert len(adjuvant.recommendations) > 0, "NP-10 替代推荐为空"
    assert not adjuvant.recommendations["eco_toxicity_tier"].eq(ECO_TIERS[-1]).any(), "推荐中出现高风险材料"
    print(f"PASS 3/7 小麦强蜡质叶面得到 {len(adjuvant.recommendations)} 条 NP-10 绿色替代建议。")

    window.tabs.setCurrentWidget(benchmark)
    benchmark.n_budget.setValue(7)
    benchmark.n_seeds.setValue(2)
    benchmark.run_button.click()
    wait("四策略回测", benchmark.status)
    result = benchmark.benchmark_result
    assert result is not None and tuple(result["curves"]) == STRATEGIES, benchmark.status.text()
    assert result["n_budget"] == 7 and result["n_seeds"] == 2, "回测未使用指定预算和种子"
    expected_ledger = field_reduction_ledger(10000, 4, 30.0, 32.0, 64.0, 180.0, 2.5, 3.2)
    assert benchmark.ledger_result == expected_ledger, "田间账本与核心引擎数值不一致"
    benchmark.figures_button.click()
    wait("300 DPI 科研出图", benchmark.publication_status)
    assert benchmark.figure_inputs.get("pareto_mask") is run.pareto_mask, "配图未复用原始 Pareto 掩码"
    assert benchmark.figure_inputs.get("recommendations_df") is run.recommendations, "配图未复用推荐结果"
    assert benchmark.figure_inputs.get("pareto_subtitle") == pareto_projection, "缺少三目标投影说明"
    assert {"droplet_fitting.png", "pareto_front.png", "benchmark_convergence.png"} <= benchmark.generated_figures.keys()
    assert all(benchmark.figure_previews[name].has_image for name in benchmark.generated_figures)
    print(f"PASS 4/7 四策略（预算 7，种子 2），等效减施 50.00%，{len(benchmark.generated_figures)} 张同源 300 DPI 配图。")

    window.tabs.setCurrentWidget(calibration)
    calibration.run_target_button.click()
    wait("15 组几何靶标标定", calibration.target_status)
    target = calibration.target_result
    assert target is not None and len(target["records_df"]) == 15, calibration.target_status.text()
    assert target["mae_deg"] < 1.0 and target["passed"] is True, calibration.target_status.text()
    assert calibration.physical_summary["n_pairs"] == 6, "预置实体对照配对数异常"
    calibration.physical_canvas.canvas.draw()
    bland = calibration.physical_canvas.figure.axes[1]
    assert "Bland" in bland.get_title() and len(bland.lines) == 3 and len(bland.collections) == 1
    print(f"PASS 5/7 几何靶标 15/15，MAE {target['mae_deg']:.4f}°；6 组实体配对及 Bland–Altman 图有效。")

    window.tabs.setCurrentIndex(5)
    assert window.tabs.count() == 6 and window.tabs.tabText(5) == "AI 助手"
    assert window.tabs.currentWidget() is window.agent_tab
    tools = AgentTools(window.agent_tab.orchestrator.workspace)
    assert len({spec["name"] for spec in tools.schemas()}) == 21
    readonly = {spec["name"]: spec for spec in tools.schemas(read_only=True)}
    assert len(readonly) == 7
    assert set(readonly["inspect_calibration"]["parameters"]["properties"]) == {"limit", "offset"}
    vision.apply_fit_settings(camera_pitch_deg=65)
    assert vision.recalculate()
    wait("顶视保护", vision.status)
    assert vision.last_measurement["perspective_mode"] == "TOP_DOWN_FALLBACK"
    assert not vision.append_button.isEnabled() and not vision.append_sample()
    try:
        tools.execute("request_append_measurement", {"params": vision._feature_values()})
    except ValueError as error:
        assert "顶视" in str(error)
    else:
        raise AssertionError("顶视参考未拦截助手写回。")
    assert len(window.dataset_df) == 33
    print("PASS 6/7 AI 助手 · 21 个工具，7 个只读，标定禁止重算，顶视写回已拦截。")
    window.tabs.setCurrentIndex(0)
    spray = window.vision_tab.spray
    window.vision_tab.load_spray_demo()
    wait("叶面雾滴分析", spray.status)
    assert spray.result is not None and len(spray.result.drops) == 6, spray.status.text()
    assert not spray.isHidden() and window.vision_tab.last_measurement is None
    print("PASS 7/7 拍测内雾滴分析 · 合成示例 6 个候选。")


def main(argv: list[str] | None = None) -> int:
    """运行 Qt 事件循环，或依次执行六个真实模块的冒烟检查。"""
    parser = argparse.ArgumentParser(description="LeafDrop AI 原生 Qt 桌面应用")
    parser.add_argument("--smoke-test", action="store_true", help="运行六模块端到端冒烟检查")
    parser.add_argument("--offscreen", action="store_true", help="默认使用 Qt 离屏平台")
    args, qt_args = parser.parse_known_args(argv)
    if args.smoke_test or args.offscreen:
        os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

    from PySide6.QtWidgets import QApplication

    from ui.main_window import LeafDropMainWindow
    from ui.tab_benchmark import PARETO_PROJECTION

    app = QApplication.instance() or QApplication([sys.argv[0], *qt_args])
    app.setApplicationName("LeafDrop AI")
    window = LeafDropMainWindow(load_demo=not args.smoke_test)
    window.show()
    if not args.smoke_test:
        return app.exec()
    try:
        print(f"Qt platform: {app.platformName()}")
        _smoke_test(window, PARETO_PROJECTION)
    except Exception as error:
        print(f"FAIL LeafDrop AI 冒烟检查：{error}", file=sys.stderr)
        return 1
    finally:
        try:
            window.close()
            tasks_finished = window.wait_for_background_tasks(30000)
            if not tasks_finished:
                print("WARN LeafDrop AI 后台任务未在 30 秒内结束。", file=sys.stderr)
        finally:
            app.processEvents()
    if not tasks_finished:
        return 1
    print("LeafDrop AI smoke test: 7 passed, 0 failed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
