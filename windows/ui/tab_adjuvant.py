"""绿色助剂与壁材筛选、替代对照及完整物性台账。"""

import pandas as pd
from matplotlib.patches import Rectangle
from PySide6.QtCore import QSignalBlocker, Signal
from PySide6.QtWidgets import QCheckBox, QLineEdit, QFormLayout, QHBoxLayout, QSpinBox, QVBoxLayout, QWidget

from core.formulation_db import (
    ADJUVANT_CATEGORIES, CROP_WETTABILITY_PROFILES, adjuvant_dataframe, get_adjuvant,
    recommend_green_adjuvants,
)
from ui.theme import ACCENT, ECO_TIER_COLORS, PRIMARY
from ui.widgets import (
    Collapsible, DataFrameTable, MplCanvas, adjuvant_label, card, compact_combo, decimal_input, label, scroll_area,
)


CATALOG_LABELS = {
    "name_zh": "中文名称", "name_en": "英文名称", "key": "库编号", "category": "类别", "hlb": "HLB",
    "surface_tension_mn_m": "表面张力 (mN/m)", "cmc_mg_l": "CMC (mg/L)",
    "eco_toxicity_tier": "生态风险分级", "biodegradability": "生物降解性", "eco_score": "生态分",
    "cost_cny_per_kg": "参考单价 (元/kg)", "recommended_dosage_pct": "推荐用量 (%)",
    "compatibility_notes": "配伍注意事项", "reason": "推荐理由", "suitability_score": "匹配分",
    "eco_score_reduction": "生态分下降", "tension_diff_mn_m": "表面张力差 (mN/m)", "aliases": "别名",
}
_DISPLAY_COLUMNS = tuple(CATALOG_LABELS)[:13]


class AdjuvantTab(QWidget):
    """按作物、配伍类别和生态约束对助剂进行即时筛选。"""

    recommendations_updated = Signal()

    def __init__(self):
        super().__init__()
        self.catalog = adjuvant_dataframe()
        self.recommendations = pd.DataFrame()

        content = QWidget()
        body = QVBoxLayout(content)
        body.addWidget(self._filter_panel())
        self.status = label("", "notice")
        body.addWidget(self.status)
        chart, chart_layout = card("助剂物性与作物润湿靶标")
        self.canvas = MplCanvas("HLB 与表面张力，含作物窗口和替代推荐")
        chart_layout.addWidget(self.canvas)
        body.addWidget(chart)
        results, result_layout = card("推荐替代排行")
        self.recommendation_table = DataFrameTable("绿色助剂推荐排行", min_height=210)
        result_layout.addWidget(self.recommendation_table)
        body.addWidget(results)
        self.catalog_table = DataFrameTable("完整绿色助剂、壁材和对照目录", min_height=224)
        self.catalog_table.set_frame(self.catalog, tier_column="eco_toxicity_tier", labels=CATALOG_LABELS)
        self.catalog_panel = Collapsible(f"查看全部 {len(self.catalog)} 种材料", self.catalog_table)
        body.addWidget(self.catalog_panel)
        body.addStretch()
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll_area(content))
        self.refresh_recommendations()

    def _filter_panel(self):
        panel, layout = card("作物场景与绿色筛选")
        self.crop_combo = compact_combo()
        for key, profile in CROP_WETTABILITY_PROFILES.items():
            self.crop_combo.addItem(profile["name"], key)
        self.category_combo = compact_combo()
        self.category_combo.addItem("全部类别", None)
        for category in ADJUVANT_CATEGORIES:
            self.category_combo.addItem(category, category)
        self.replace_combo = compact_combo()
        self.replace_combo.view().setMinimumWidth(330)
        self.replace_combo.addItem("无对照（综合推荐）", None)
        for row in self.catalog.itertuples():
            self.replace_combo.addItem(adjuvant_label(row.key), row.key)
        self.max_eco_spin = decimal_input(4.5, minimum=0, maximum=10.0, decimals=1, step=.1)
        self.allow_silicone_check = QCheckBox("允许有机硅助剂")
        self.allow_silicone_check.setChecked(True)
        self.top_k_spin = QSpinBox()
        self.top_k_spin.setRange(1, 15)
        self.top_k_spin.setValue(8)

        selectors, limits = QFormLayout(), QFormLayout()
        self.keyword = QLineEdit()
        self.keyword.setPlaceholderText("名称、别名或材料属性")
        self.keyword.editingFinished.connect(self.refresh_recommendations)
        selectors.addRow("关键词", self.keyword)
        selectors.addRow("作物叶面", self.crop_combo)
        selectors.addRow("材料类别", self.category_combo)
        selectors.addRow("待替换对照", self.replace_combo)
        limits.addRow("生态分上限", self.max_eco_spin)
        limits.addRow("显示条数", self.top_k_spin)
        limits.addRow(self.allow_silicone_check)
        grid = QHBoxLayout()
        grid.addLayout(selectors, 2)
        grid.addLayout(limits, 1)
        layout.addLayout(grid)
        for control in (self.crop_combo, self.category_combo, self.replace_combo):
            control.currentIndexChanged.connect(self.refresh_recommendations)
        self.max_eco_spin.valueChanged.connect(self.refresh_recommendations)
        self.top_k_spin.valueChanged.connect(self.refresh_recommendations)
        self.allow_silicone_check.toggled.connect(self.refresh_recommendations)
        return panel

    def apply_adjuvants(self, result):
        filters = result["filters"]
        reference = result.get("replaces")
        for combo, value in ((self.crop_combo, result["crop"]), (self.category_combo, filters.get("category")),
                             (self.replace_combo, reference["key"] if reference else None)):
            with QSignalBlocker(combo):
                combo.setCurrentIndex(combo.findData(value))
        self.keyword.setText(filters.get("keyword", ""))
        for control, value in ((self.max_eco_spin, filters.get("max_eco_score", 4.5)),
                               (self.top_k_spin, 15 if self.keyword.text() else 6)):
            with QSignalBlocker(control):
                control.setValue(value)
        with QSignalBlocker(self.allow_silicone_check):
            self.allow_silicone_check.setChecked(filters.get("allow_silicone", True))
        self._show_records(result["recommendations"], result)

    def refresh_recommendations(self):
        """更新当前筛选条件对应的推荐、色标和比较散点图。"""
        crop = self.crop_combo.currentData()
        replace = self.replace_combo.currentData()
        records = recommend_green_adjuvants(
            target_crop_wettability=crop, max_eco_score=self.max_eco_spin.value(),
            allow_silicone=self.allow_silicone_check.isChecked(), category=self.category_combo.currentData(),
            replace_key=replace, top_k=len(self.catalog),
        )
        keyword = self.keyword.text().strip().casefold()
        if keyword and keyword not in f"{crop} {CROP_WETTABILITY_PROFILES[crop]['name']}".casefold():
            alias = (get_adjuvant(keyword) or {}).get("key")
            records = [r for r in records if r["key"] == alias or any(keyword in str(v).casefold() for v in r.values())]
        records = records[:self.top_k_spin.value()]
        filters = dict(crop=crop, max_eco_score=self.max_eco_spin.value(),
                       allow_silicone=self.allow_silicone_check.isChecked(), keyword=keyword)
        if replace:
            filters["replace_key"] = replace
        if category := self.category_combo.currentData():
            filters["category"] = category
        self._show_records(records, dict(filters=filters, crop=crop, recommendations=records))

    def _show_records(self, records, result):
        self.analysis = result
        crop, replace = self.crop_combo.currentData(), self.replace_combo.currentData()
        fields = [*_DISPLAY_COLUMNS, "reason", "suitability_score"]
        if replace:
            fields.extend(("eco_score_reduction", "tension_diff_mn_m"))
        self.recommendations = pd.DataFrame(records).reindex(columns=fields)
        self.recommendation_table.set_frame(
            self.recommendations, tier_column="eco_toxicity_tier", labels=CATALOG_LABELS,
        )
        profile = CROP_WETTABILITY_PROFILES[crop]
        reference = get_adjuvant(replace)
        headline = f"{profile['name']} · {len(records)} 种符合条件的助剂"
        if reference:
            headline += f" · 对照 {reference['name_zh']}"
        self.status.setText(headline if records else f"{headline}。可调整类别或生态分上限。")
        self.canvas.clear_and_draw(lambda figure: self._draw_catalog(figure, profile, reference))
        self.recommendations_updated.emit()

    def _draw_catalog(self, figure, profile, reference):
        axis = figure.add_subplot()
        for tier, (color, _) in ECO_TIER_COLORS.items():
            points = self.catalog[self.catalog["eco_toxicity_tier"] == tier]
            axis.scatter(points["hlb"], points["surface_tension_mn_m"], color=color,
                         alpha=.56, edgecolors="white", s=43, label=tier)
        x, y = profile["hlb"], profile["surface_tension_mn_m"]
        axis.add_patch(Rectangle(
            (x - 1.5, y - 4), 3, 8, facecolor="#A9DCD2", alpha=.38, edgecolor=PRIMARY,
            linestyle="--", label="作物靶标示意（±1.5 HLB / ±4 mN/m）",
        ))
        origin = (x, y)
        if reference:
            origin = (reference["hlb"], reference["surface_tension_mn_m"])
            axis.scatter(*origin, marker="X", color=ACCENT, edgecolors="white", s=115, zorder=4,
                         label=f"待替换 · {reference['name_zh']}")
        for index, row in enumerate(self.recommendations.head(3).itertuples(), start=1):
            point = (row.hlb, row.surface_tension_mn_m)
            axis.annotate("", xy=point, xytext=origin, arrowprops={
                "arrowstyle": "->", "linestyle": "--", "color": PRIMARY, "alpha": .75,
            })
            axis.scatter(*point, s=105, facecolors="none", edgecolors=PRIMARY, linewidths=1.5, zorder=5)
            axis.annotate(str(index), point, xytext=(6, 5), textcoords="offset points", color=PRIMARY)
        axis.set(xlabel="亲水亲油平衡 HLB", ylabel="表面张力 (mN/m)")
        axis.grid(alpha=.17)
        axis.set_axisbelow(True)
        axis.legend(frameon=False, fontsize=9, loc="best")
