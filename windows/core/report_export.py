"""导出安全的 Excel 台账、离线 HTML 报告及 300 DPI 科研图。"""

from base64 import b64encode
from html import escape
from io import BytesIO
import json
from math import isfinite
from numbers import Real
from threading import RLock
import unicodedata

import cv2
import matplotlib
from matplotlib.backends.backend_agg import FigureCanvasAgg
from matplotlib.figure import Figure
import numpy as np
from openpyxl import Workbook
from openpyxl.cell.cell import ILLEGAL_CHARACTERS_RE
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter
import pandas as pd
from PIL import Image

from core.benchmark import STRATEGIES, STRATEGY_COLORS
from core.contact_angle import render_annotated_image


_GREEN = "#0F766E"
LEDGER_LABELS = {
    "area_mu": "种植面积 (亩)", "sprays_per_year": "年度喷施次数",
    "baseline_ai_g_per_mu": "基准单次有效成分用量 (g/亩)", "baseline_retention_pct": "基准滞留率 (%)",
    "optimized_retention_pct": "优化后滞留率 (%)", "ai_price_cny_per_kg": "有效成分单价 (元/kg)",
    "baseline_adjuvant_cost_per_mu": "基准单次助剂成本 (元/亩)",
    "optimized_adjuvant_cost_per_mu": "优化后单次助剂成本 (元/亩)",
    "retention_ratio": "基准与优化滞留率之比", "reduction_ratio": "等效减施率",
    "reduction_ratio_pct": "等效减施率 (%)", "baseline_annual_ai_g_per_mu": "基准年用药量 (g/亩)",
    "optimized_ai_g_per_mu": "优化后单次用药量 (g/亩)", "annual_ai_saved_g_per_mu": "年省药量 (g/亩)",
    "annual_ai_saved_total_kg": "年省药总量 (kg)", "ai_cost_saved_cny_per_mu": "年省药成本 (元/亩)",
    "adjuvant_delta_cny_per_mu": "年助剂成本差额 (元/亩)", "net_savings_cny_per_mu": "年净收益 (元/亩)",
    "total_annual_net_savings_wan": "总年净收益 (万元)", "annual_env_loss_reduction_kg_per_10k_mu": "万亩年环境减排 (kg)",
    "assumptions": "测算口径",
}
SUMMARY_LABELS = {
    "mean_rounds_to_target": "达标种子的平均试验数", "reach_rate_pct": "达标率 (%)",
    "censored_mean_rounds": "计入未达标的平均试验数", "final_hv_mean": "预算终点平均超体积",
    "final_min_angle_mean": "预算终点平均最低接触角 (°)", "final_best_retention_mean": "预算终点平均最佳滞留量或包封率",
    "experiment_reduction_pct": "试验次数节省 (%)", "hypervolume_gain_pct": "超体积提升 (%)",
    "angle_reduction_pct": "接触角降幅 (%)",
}
CALIBRATION_LABELS = {
    "true_angle_deg": "标准靶标角 (°)", "tilt_deg": "设定倾角 (°)",
    "measured_angle_deg": "实测接触角 (°)", "measured_tilt_deg": "实测倾角 (°)",
    "reference_angle_deg": "对照仪器接触角 (°)", "commercial_angle_deg": "商用仪器接触角 (°)",
    "leafdrop_angle_deg": "LeafDrop 接触角 (°)", "error_deg": "误差 (°)", "abs_error_deg": "绝对误差 (°)",
    "theta_circle": "圆拟合接触角 (°)", "theta_height_width": "高宽接触角 (°)", "theta_poly_avg": "局部多项式角 (°)",
    "mae_deg": "平均绝对误差 MAE (°)", "rmse_deg": "均方根误差 RMSE (°)",
    "max_error_deg": "最大绝对误差 (°)", "r2": "决定系数 R²", "bias_deg": "平均差 Bias (°)",
    "n_pairs": "配对测量数", "loa_lower_deg": "一致性下限 (°)", "loa_upper_deg": "一致性上限 (°)",
}
_VISION_LABELS = {
    "perspective_mode": "测量视角", "apparent_theta_avg": "透视校正前表观角 (°)",
    "estimated_pitch_deg": "估计/设定俯角 (°)", "orientation_correction_deg": "全向纠偏角 (°)",
    "baseline_confidence": "基线置信度", "baseline_method_note": "基线识别方法",
    "theta_left": "左接触角 (°)", "theta_right": "右接触角 (°)", "theta_avg": "平均接触角 (°)",
    "theta_asymmetry": "左右角差 (°)", "theta_circle": "圆拟合角 (°)", "theta_ellipse_avg": "椭圆平均角 (°)",
    "theta_height_width": "高宽法角 (°)", "theta_poly_avg": "多项式平均角 (°)",
    "baseline_tilt_deg": "叶面倾角 (°)", "drop_height_px": "液滴高度 (px)", "base_width_px": "接触线宽度 (px)",
    "aspect_ratio": "高宽比", "spreading_factor": "铺展因子", "wetting_grade": "润湿等级",
    "t_s": "时间 (s)", "frame_index": "帧序号",
}


def _is_top_down_placeholder(key):
    return "theta" in str(key) or key == "spreading_factor"


def _mask_top_down_placeholders(frame):
    """仅在导出副本中清空顶视帧无法测得的接触角和铺展因子。"""
    if frame is None or "perspective_mode" not in frame:
        return frame
    top_down = frame["perspective_mode"].eq("TOP_DOWN_FALLBACK")
    columns = [key for key in frame if _is_top_down_placeholder(key)]
    if columns and top_down.any():
        frame = frame.copy()
        frame.loc[top_down, columns] = np.nan
    return frame


def _cell_value(value):
    if isinstance(value, np.generic):
        value = value.item()
    if value is None or value is pd.NA or value is pd.NaT or (isinstance(value, Real) and not isfinite(value)):
        return None
    if isinstance(value, (list, tuple, dict, np.ndarray)):
        value = value.tolist() if isinstance(value, np.ndarray) else value
        value = json.dumps(value, ensure_ascii=False, default=str)
    if isinstance(value, str):
        return ILLEGAL_CHARACTERS_RE.sub("", value)
    if getattr(value, "tzinfo", None) is not None:
        return value.isoformat()
    return value


def _text_width(value):
    return max((sum(2 if unicodedata.east_asian_width(char) in "WF" else 1 for char in line)
                for line in str(value).splitlines()), default=0)


def _sheet(workbook, name, headers, rows):
    sheet = workbook.create_sheet(name)
    headers = tuple(headers) or ("状态",)
    widths = [_text_width(header) for header in headers]
    for index, header in enumerate(headers, 1):
        cell = sheet.cell(1, index, _cell_value(str(header)))
        cell.data_type = "s"
        cell.font = Font(bold=True, color="FFFFFF")
        cell.fill = PatternFill("solid", fgColor=_GREEN[1:])
    for row_index, row in enumerate(rows, 2):
        for column, raw in enumerate(row, 1):
            value = _cell_value(raw)
            cell = sheet.cell(row_index, column, value)
            if isinstance(value, str):
                cell.data_type = "s"
            numeric = isinstance(value, Real) and not isinstance(value, bool)
            if numeric:
                cell.number_format = "0.0000"
            if value is not None:
                width = _text_width(f"{value:.4f}" if numeric else value)
                widths[column - 1] = max(widths[column - 1], width)
                if width > 60:
                    cell.alignment = Alignment(wrap_text=True, vertical="top")
    for index, width in enumerate(widths, 1):
        sheet.column_dimensions[get_column_letter(index)].width = min(66, max(12, width + 3))
    sheet.freeze_panes = "A2"
    sheet.auto_filter.ref = sheet.dimensions


def _frame_sheet(workbook, name, frame):
    _sheet(workbook, name, frame.columns, frame.itertuples(index=False, name=None))


def _benchmark_sheets(workbook, result):
    curves = result.get("curves", {})
    if curves:
        joined = pd.concat([frame.assign(策略=strategy) for strategy, frame in curves.items()], ignore_index=True)
        _frame_sheet(workbook, "回测曲线", joined[["策略", *[name for name in joined if name != "策略"]]])
    if "summary" in result:
        summary = pd.DataFrame.from_dict(result["summary"], orient="index").rename(columns=SUMMARY_LABELS)
        _frame_sheet(workbook, "回测汇总", summary.rename_axis("策略").reset_index())
    if "traces" in result:
        rows = ((seed, strategy, step, row + 1, step <= result.get("n_init", 0))
                for seed, strategies in result["traces"].items() for strategy, selection in strategies.items()
                for step, row in enumerate(selection, start=1))
        _sheet(workbook, "回测轨迹", ("种子", "策略", "试验轮次", "配方池行号", "共同初始试验"), rows)


def export_excel_report(
    vision_df=None, calibration_df=None, physical_cal_df=None, recommendations_df=None, history_df=None,
    benchmark_result=None, ledger_result=None, adjuvants_df=None, *, benchmark_history_df=None,
) -> bytes:
    """按输入生成独立中文工作表，所有文本均以字符串写入 Excel。"""
    workbook = Workbook()
    workbook.remove(workbook.active)
    vision_df = _mask_top_down_placeholders(vision_df)
    frames = (
        ("视觉测角台账", vision_df), ("几何靶标标定", calibration_df), ("实体对比标定", physical_cal_df),
        ("AI处方建议", recommendations_df), ("历史配方表", history_df), ("回测配方池", benchmark_history_df),
    )
    for name, frame in frames:
        if frame is not None:
            _frame_sheet(workbook, name, frame)
    sources = [(name, frame.attrs.get("case_name"), frame.attrs.get("data_disclaimer"))
               for name, frame in frames[-2:] if frame is not None]
    if sources:
        _sheet(workbook, "数据来源", ("工作表", "案例", "数据声明"), sources)
    if benchmark_result:
        _benchmark_sheets(workbook, benchmark_result)
    if ledger_result:
        _sheet(workbook, "田间减施账本", ("项目", "测算值"),
               ((LEDGER_LABELS.get(key, key), value) for key, value in ledger_result.items()))
    if adjuvants_df is not None:
        _frame_sheet(workbook, "绿色助剂库", adjuvants_df)
    if not workbook.worksheets:
        _sheet(workbook, "导出说明", ("状态",), [("当前没有可导出的测量或配方结果。",)])
    with BytesIO() as output:
        workbook.save(output)
        return output.getvalue()


def _html_value(value):
    value = _cell_value(value)
    if value is None:
        return "—"
    return escape(f"{value:.4f}" if isinstance(value, float) else str(value))


def _html_table(headers, rows):
    head = "".join(f'<th scope="col">{escape(str(header))}</th>' for header in headers)
    body = "".join("<tr>" + "".join(f"<td>{_html_value(value)}</td>" for value in row) + "</tr>" for row in rows)
    return f"<table><thead><tr>{head}</tr></thead><tbody>{body}</tbody></table>"


def _html_frame(frame, labels):
    return _html_table((labels.get(name, name) for name in frame), frame.itertuples(index=False, name=None))


def _document(title, content):
    safe_title = escape(str(title))
    return f"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>{safe_title}</title><style>
:root {{ color: #183935; background: #eef6f4; font-family: "Microsoft YaHei", "Noto Sans CJK SC", sans-serif; }}
body {{ max-width: 1020px; margin: 2rem auto; padding: 0 1.25rem 2rem; }}
header {{ padding: 1rem 1.5rem; background: #0f766e; color: white; border-radius: .5rem; }}
h1 {{ margin: .25rem 0; }} h2 {{ color: #0f625a; }}
section {{ padding: .1rem 1.1rem 1rem; background: white; margin: 1rem 0; }}
.table-wrap {{ overflow-x: auto; }} table {{ width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }}
th, td {{ text-align: left; padding: .45rem .55rem; border-bottom: 1px solid #d9e7e5; }} th {{ background: #e2f1ed; }}
.figures {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 17rem), 1fr)); gap: 1rem; }}
figure {{ margin: 1rem 0; }} img {{ display: block; max-width: 100%; height: auto; }}
figcaption {{ margin-top: .4rem; text-align: center; }} .notes {{ white-space: pre-wrap; }}
@media print {{ :root, header {{ color: black; background: white; }} body {{ margin: 0; padding: 0; }}
section {{ padding: 0; }} h2 {{ break-after: avoid; }} figure, tr {{ break-inside: avoid; }}
thead {{ display: table-header-group; }} .table-wrap {{ overflow: visible; }} }}
</style></head><body><header><h1>{safe_title}</h1></header>
{content}
</body></html>"""


def _embedded_image(data, caption):
    label = escape(caption)
    image = b64encode(data).decode("ascii")
    return f'<figure><img src="data:image/png;base64,{image}" alt="{label}"><figcaption>{label}</figcaption></figure>'


def _image_png(bgr):
    try:
        ok, encoded = cv2.imencode(".png", bgr)
    except cv2.error as error:
        raise ValueError("报告中的测角图像无法编码为 PNG。") from error
    if not ok:
        raise ValueError("报告中的测角图像无法编码为 PNG。")
    return encoded.tobytes()


def export_wetting_report_html(
    measurement_result: dict, title: str = "LeafDrop AI 叶面润湿与接触角检测报告",
    sequence_df: pd.DataFrame | None = None, notes: str = "",
) -> str:
    """返回可离线查看和打印的润湿测量报告，内嵌原图与校正图。"""
    top = measurement_result.get("perspective_mode") == "TOP_DOWN_FALLBACK"
    labels = _VISION_LABELS
    if top:
        labels = {k: v for k, v in labels.items() if not _is_top_down_placeholder(k)}
        labels.update(base_width_px="等效铺展直径 (px)", drop_height_px="短轴 (px)")
    metrics = _html_table(("指标", "测量结果"), ((label, measurement_result[key])
                          for key, label in labels.items() if key in measurement_result))
    images = []
    original = measurement_result.get("original_bgr", measurement_result.get("image_bgr"))
    if original is not None:
        images.append(_embedded_image(_image_png(original), "倾角校正前"))
    annotated = measurement_result.get("annotated")
    if annotated is None:
        annotated = render_annotated_image(None, measurement_result)
    images.append(_embedded_image(_image_png(annotated), "顶视铺展参考" if top else "水平校正、接触点与切线"))
    sections = [f'<section><h2>光学测量</h2><div class="figures">{"".join(images)}</div>{metrics}</section>']
    if notices := measurement_result.get("warnings"):
        items = "".join(f"<li>{escape(str(item))}</li>" for item in notices)
        sections.append(f"<section><h2>复核提示</h2><ul>{items}</ul></section>")
    if sequence_df is not None and not sequence_df.empty:
        sequence_df = _mask_top_down_placeholders(sequence_df)
        sections.append(f'<section><h2>动态润湿</h2><div class="table-wrap">{_html_frame(sequence_df, _VISION_LABELS)}</div></section>')
    if notes:
        sections.append(f'<section><h2>实验备注</h2><p class="notes">{escape(str(notes))}</p></section>')
    return _document(title, "\n".join(sections))


_FIGURE_LOCK = RLock()
_FIGURE_SETTINGS = {
    "font.family": "sans-serif", "font.sans-serif": ["Microsoft YaHei", "SimHei", "Noto Sans CJK SC", "DejaVu Sans"],
    "axes.unicode_minus": False, "axes.spines.top": False, "axes.spines.right": False,
    "font.size": 11, "axes.titleweight": "bold", "axes.labelcolor": "#183535", "text.color": "#183535",
}


def _png(figure):
    FigureCanvasAgg(figure)
    with BytesIO() as output:
        figure.savefig(output, format="png", dpi=300, facecolor="white")
        output.seek(0)
        with Image.open(output) as image:
            dpi = image.info.get("dpi", (0, 0))
            size = tuple(round(value * 300) for value in figure.get_size_inches())
            if image.format != "PNG" or image.size != size or any(abs(value - 300) > 1 for value in dpi):
                raise ValueError("科研图的 PNG 格式、像素尺寸或分辨率无效。")
            image.verify()
        return output.getvalue()


def _calibration_frame(result):
    records = result.get("records_df")
    if records is None:
        records = result.get("records")
    return pd.DataFrame(records)


def _calibration_figure(records):
    if records.empty or not {"true_angle_deg", "error_deg"}.issubset(records):
        raise ValueError("几何标定图需要标准接触角和测量误差数据。")
    figure = Figure(figsize=(7.2, 4.6), layout="constrained")
    axis = figure.add_subplot()
    axis.axhspan(-2, 2, color=_GREEN, alpha=.07, label="允许误差范围 (±2°)")
    axis.axhline(0, color="#586D70", linewidth=1)
    groups = records.groupby("tilt_deg", sort=True) if "tilt_deg" in records else [(None, records)]
    for index, (tilt, values) in enumerate(groups):
        ordered = values.sort_values("true_angle_deg")
        label = f"基线倾角 {tilt:+g}°" if tilt is not None else "实测误差"
        axis.plot(ordered["true_angle_deg"], ordered["error_deg"], ".-", color=STRATEGY_COLORS[index % 4], label=label)
    axis.set(title="解析靶标接触角标定", xlabel="标准靶标角 (°)", ylabel="实测角 − 标准角 (°)")
    axis.grid(alpha=.17)
    axis.legend(frameon=False, loc="best")
    return figure


def _pair_columns(frame, summary):
    reference = (summary.get("reference_col"), "reference_angle_deg", "reference_deg", "commercial_angle_deg",
                 "commercial_deg", "instrument_angle_deg", "standard_angle_deg", "true_angle_deg", "reference", "对照角 (°)")
    measured = (summary.get("measured_col"), "measured_angle_deg", "leafdrop_angle_deg", "leafdrop_deg",
                "detected_angle_deg", "leafdrop_theta_deg", "measured", "theta_avg", "实测角 (°)")
    return (next((name for name in names if name is not None and name in frame), None)
            for names in (reference, measured))


def _physical_pairs(frame, summary):
    ref, measured = _pair_columns(frame, summary)
    if ref and measured:
        pairs = frame[[ref, measured]].apply(pd.to_numeric, errors="coerce").to_numpy(float)
    elif {"mean_deg", "difference_deg"}.issubset(frame):
        averages, differences = frame[["mean_deg", "difference_deg"]].apply(pd.to_numeric, errors="coerce").to_numpy(float).T
        pairs = np.column_stack((averages - differences / 2, averages + differences / 2))
    else:
        return np.empty((0, 2))
    return pairs[np.isfinite(pairs).all(axis=1)]


def _physical_statistics(pairs, provided):
    stats = {}
    if len(pairs):
        reference, measured = pairs.T
        differences = measured - reference
        squares = differences**2
        bias = float(differences.mean())
        stats.update(n_pairs=len(pairs), mae_deg=float(np.abs(differences).mean()),
                     rmse_deg=float(np.sqrt(squares.mean())), bias_deg=bias)
        total = np.sum((reference - reference.mean())**2)
        if total > 0:
            stats["r2"] = float(1 - squares.sum() / total)
        if len(pairs) >= 2:
            interval = float(1.96 * differences.std(ddof=1))
            stats.update(loa_lower_deg=bias - interval, loa_upper_deg=bias + interval)
    aliases = {
        "n_pairs": ("n_pairs", "count", "n"), "mae_deg": ("mae_deg", "mae", "MAE"),
        "rmse_deg": ("rmse_deg", "rmse", "RMSE"), "r2": ("r2", "r_squared", "r2_score", "R²", "R2"),
        "bias_deg": ("bias_deg", "mean_bias_deg", "bias", "Bias"),
        "loa_lower_deg": ("loa_lower_deg", "loa_lower"), "loa_upper_deg": ("loa_upper_deg", "loa_upper"),
    }
    for key, names in aliases.items():
        value = next((provided[name] for name in names if provided.get(name) is not None), None)
        if value is not None:
            stats[key] = value
    return stats


def _physical_figures(pairs):
    reference, measured = pairs.T
    difference = measured - reference
    bound = [float(pairs.min()), float(pairs.max())]
    if bound[0] == bound[1]:
        bound = [bound[0] - 1, bound[1] + 1]
    calibration = Figure(figsize=(6, 4.8), layout="constrained")
    axis = calibration.add_subplot()
    axis.scatter(reference, measured, color=_GREEN, s=42, label="配对试验")
    axis.plot(bound, bound, "--", linewidth=1, color="#64748B", label="一致线 (y = x)")
    axis.set(title="实体或商用仪器对照标定", xlabel="对照接触角 (°)", ylabel="LeafDrop 接触角 (°)")
    axis.set_aspect("equal", adjustable="box")
    axis.legend(frameon=False)
    axis.grid(alpha=.17)
    bland_altman = Figure(figsize=(6, 4.8), layout="constrained")
    axis = bland_altman.add_subplot()
    axis.scatter(pairs.mean(axis=1), difference, color=_GREEN, s=42)
    bias = difference.mean()
    axis.axhline(bias, color=_GREEN, label=f"平均差 {bias:+.2f}°")
    if len(pairs) >= 2:
        interval = 1.96 * difference.std(ddof=1)
        axis.axhline(bias + interval, color="#B45309", linestyle="--", label="一致性界限 (±1.96σ)")
        axis.axhline(bias - interval, color="#B45309", linestyle="--")
    axis.set(title="Bland–Altman 差值分析", xlabel="配对接触角均值 (°)", ylabel="LeafDrop − 对照 (°)")
    axis.legend(frameon=False)
    axis.grid(alpha=.17)
    return calibration, bland_altman


def export_calibration_report_html(
    target_cal_result: dict | None = None, physical_cal_summary: dict | None = None,
    physical_df: pd.DataFrame | None = None, title: str = "LeafDrop AI 双层光学标定验证报告",
) -> str:
    """导出解析靶标误差与实体对照统计，内嵌标定和 Bland–Altman 图。"""
    sections = []
    with _FIGURE_LOCK, matplotlib.rc_context(_FIGURE_SETTINGS):
        if target_cal_result is not None:
            records = _calibration_frame(target_cal_result)
            rows = [(CALIBRATION_LABELS[key], target_cal_result.get(key))
                    for key in ("mae_deg", "rmse_deg", "max_error_deg")]
            if "passed" in target_cal_result:
                rows.append(("精度判定", "通过" if target_cal_result["passed"] else "未通过"))
            stats = _html_table(("标准靶标指标", "测量结果"), rows)
            chart, table = "", ""
            if not records.empty:
                chart = _embedded_image(_png(_calibration_figure(records)), "几何靶标接触角误差")
                table = f'<div class="table-wrap">{_html_frame(records, CALIBRATION_LABELS)}</div>'
            sections.append(f"<section><h2>第一层 · 几何靶标标定</h2>{stats}{chart}{table}</section>")
        if physical_cal_summary is not None or physical_df is not None:
            summary = physical_cal_summary or {}
            frame = physical_df if physical_df is not None else _calibration_frame(summary)
            pairs = _physical_pairs(frame, summary)
            metrics = _physical_statistics(pairs, summary)
            stat_table = _html_table(("实体对照指标", "测量结果"),
                                     ((CALIBRATION_LABELS[key], value) for key, value in metrics.items()))
            charts, rows = "", ""
            if len(pairs):
                calibration, agreement = _physical_figures(pairs)
                charts = '<div class="figures">' + _embedded_image(_png(calibration), "实体对照标定图")
                charts += _embedded_image(_png(agreement), "Bland-Altman 差值图") + "</div>"
            if not frame.empty:
                rows = f'<div class="table-wrap">{_html_frame(frame, CALIBRATION_LABELS)}</div>'
            sections.append(f"<section><h2>第二层 · 实体与商用仪器对照</h2>{stat_table}{charts}{rows}</section>")
    return _document(title, "\n".join(sections))


def _vision_figure(vision_result):
    figure = Figure(figsize=(7.2, 5.4), layout="constrained")
    axis = figure.add_subplot()
    image = render_annotated_image(None, vision_result)
    axis.imshow(cv2.cvtColor(image, cv2.COLOR_BGR2RGB))
    axis.set(title="叶面液滴剪影与接触角拟合", xlabel="水平坐标 (px)", ylabel="垂直坐标 (px)")
    return figure


def _pareto_figure(history, mask, recommendations, subtitle, angle_col, y_col):
    labels = {"contact_angle_deg": "接触角 (°)", "retention_mg_cm2": "叶面滞留量 (mg/cm²)",
              "encapsulation_eff_pct": "包封率 (%)", "eco_cost_index": "生态成本指数",
              "rainfastness_pct": "耐雨水冲刷率 (%)", "emulsion_stability_pct": "乳液稳定性 (%)"}
    if y_col is None:
        y_col = next((name for name in ("retention_mg_cm2", "encapsulation_eff_pct") if name in history), None)
    if angle_col not in history or y_col not in history or angle_col == y_col:
        raise ValueError("Pareto 图需要接触角列与不同的滞留量、包封率或指定目标列。")
    figure = Figure(figsize=(7.5, 5.2), layout="constrained")
    axis = figure.add_subplot()
    axis.scatter(history[angle_col], history[y_col], color="#899F9F", s=33, alpha=.65, label="历史试验")
    front = history.loc[mask]
    axis.scatter(front[angle_col], front[y_col], color=_GREEN, s=54, label="Pareto 前沿")
    dx, dy = f"pred_mean_{angle_col}", f"pred_mean_{y_col}"
    if recommendations is not None and not recommendations.empty and {dx, dy}.issubset(recommendations):
        axis.errorbar(recommendations[dx], recommendations[dy], xerr=recommendations.get(f"pred_std_{angle_col}"),
                      yerr=recommendations.get(f"pred_std_{y_col}"), linestyle="none", marker="D",
                      color="#B45309", capsize=3, label="AI 推荐（均值 ± 1σ）")
    title = "Pareto 前沿与下一轮配方建议"
    if subtitle:
        title = f"{title}\n{subtitle}"
    axis.set(title=title, xlabel=labels.get(angle_col, angle_col), ylabel=labels.get(y_col, y_col))
    axis.grid(alpha=.18)
    axis.legend(frameon=False)
    return figure


def _benchmark_figure(result):
    curves = result.get("curves", {})
    if not curves:
        raise ValueError("回测收敛图需要序贯策略的曲线数据。")
    figure = Figure(figsize=(10, 4.8), layout="constrained")
    axes = figure.subplots(1, 2, sharex=True)
    for axis, metric, label in zip(axes, ("hv", "min_angle"), ("支配超体积", "最低接触角 (°)")):
        for strategy, color in zip(STRATEGIES, STRATEGY_COLORS):
            if strategy in curves:
                frame = curves[strategy]
                mean, deviation = frame[f"{metric}_mean"].to_numpy(), frame[f"{metric}_std"].to_numpy()
                axis.plot(frame["step"], mean, color=color, marker="o", markersize=3, label=strategy)
                axis.fill_between(frame["step"], mean - deviation, mean + deviation, color=color, alpha=.14)
        axis.set(title=label, xlabel="累计试验次数", ylabel=label)
        axis.grid(alpha=.18)
    axes[0].legend(frameon=False, fontsize=9)
    figure.suptitle("四种序贯策略回测（均值 ± 1σ）", fontweight="bold")
    return figure


def generate_publication_figures(
    *, vision_result=None, calibration_result=None, history_df=None, pareto_mask=None,
    recommendations_df=None, benchmark_result=None, pareto_subtitle=None, angle_col="contact_angle_deg", y_col=None,
) -> dict[str, bytes]:
    """将所有可用图表渲染为经过格式、像素尺寸与 DPI 校验的 PNG。"""
    mask = None
    if pareto_mask is not None:
        mask = np.asarray(pareto_mask, dtype=bool)
        if history_df is None or history_df.empty or mask.shape != (len(history_df),):
            raise ValueError("Pareto 掩码长度必须与非空的历史配方表一致。")
    with _FIGURE_LOCK, matplotlib.rc_context(_FIGURE_SETTINGS):
        figures = {}
        if vision_result is not None:
            figures["droplet_fitting.png"] = _png(_vision_figure(vision_result))
        if calibration_result is not None:
            figures["calibration_error.png"] = _png(_calibration_figure(_calibration_frame(calibration_result)))
        if mask is not None:
            figures["pareto_front.png"] = _png(_pareto_figure(
                history_df, mask, recommendations_df, pareto_subtitle, angle_col, y_col,
            ))
        if benchmark_result is not None:
            figures["benchmark_convergence.png"] = _png(_benchmark_figure(benchmark_result))
    if not figures:
        raise ValueError("科研出图至少需要一组有效的测角、标定、Pareto 或回测数据。")
    return figures
