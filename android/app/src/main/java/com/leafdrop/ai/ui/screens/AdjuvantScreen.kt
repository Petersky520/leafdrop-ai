package com.leafdrop.ai.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leafdrop.ai.LeafDropState
import com.leafdrop.ai.LeafDropViewModel
import com.leafdrop.ai.Work
import com.leafdrop.ai.core.ADJUVANT_CATEGORIES
import com.leafdrop.ai.core.ADJUVANT_DB
import com.leafdrop.ai.core.CROP_WETTABILITY_PROFILES
import com.leafdrop.ai.core.ECO_TIERS
import com.leafdrop.ai.core.Adjuvant
import com.leafdrop.ai.core.AdjuvantRecommendation
import com.leafdrop.ai.core.getAdjuvant
import com.leafdrop.ai.ui.charts.AdjuvantScatterChart
import com.leafdrop.ai.ui.theme.LeafAmber
import com.leafdrop.ai.ui.theme.LeafAmberBg
import com.leafdrop.ai.ui.theme.LeafBorder
import com.leafdrop.ai.ui.theme.LeafDanger
import com.leafdrop.ai.ui.theme.LeafInk
import com.leafdrop.ai.ui.theme.LeafMuted
import com.leafdrop.ai.ui.theme.LeafPrimaryDark
import com.leafdrop.ai.ui.theme.LeafSurface
import kotlin.math.roundToInt

private val Catalog = ADJUVANT_DB.values.toList()
private val CategoryChoices = listOf(null) + ADJUVANT_CATEGORIES
private val ReplacementChoices = listOf(null) + Catalog.filter { it.ecoToxicityTier == ECO_TIERS.last() }

@Composable
fun AdjuvantScreen(state: LeafDropState, vm: LeafDropViewModel) {
    val settings = state.adjuvant
    val crop = CROP_WETTABILITY_PROFILES.getValue(settings.crop)
    val replacement = getAdjuvant(settings.replaceKey)
    val loading = Work.ADJUVANT in state.busy
    PageHeading("绿色助剂与壁材")
    SectionCard("作物场景与绿色筛选") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChoiceButton("作物叶面", CROP_WETTABILITY_PROFILES.keys.toList(), settings.crop,
                onSelect = { key -> vm.updateAdjuvant { it.copy(crop = key) } },
                modifier = Modifier.weight(1f)) { key -> CROP_WETTABILITY_PROFILES.getValue(key).name }
            ChoiceButton("材料类别", CategoryChoices, settings.category,
                onSelect = { category -> vm.updateAdjuvant { it.copy(category = category) } },
                modifier = Modifier.weight(1f)) { it ?: "全部类别" }
        }
        ChoiceButton("待替换高风险对照", ReplacementChoices, replacement,
            onSelect = { material -> vm.updateAdjuvant { it.copy(replaceKey = material?.key) } }) {
            it?.nameZh ?: "无对照（综合推荐）"
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("生态分上限", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            StatusLabel("${settings.maxEcoScore.toDouble().fmt(1)} / 10")
        }
        Slider(
            value = settings.maxEcoScore,
            onValueChange = { value ->
                val rounded = (value * 10).roundToInt() / 10f
                if (rounded != settings.maxEcoScore) vm.updateAdjuvant { it.copy(maxEcoScore = rounded) }
            },
            valueRange = 0f..10f,
            modifier = Modifier.testTag("adjuvant_eco_ceiling"),
        )
        ToggleRow("允许有机硅助剂", settings.allowSilicone, { enabled ->
            vm.updateAdjuvant { it.copy(allowSilicone = enabled) }
        })
    }

    val target = "${crop.name} · 润湿靶标 HLB ${crop.hlb.fmt(1)} · ${crop.surfaceTensionMnM.fmt(1)} mN/m"
    SectionCard("助剂物性与生态风险", target) {
        AdjuvantScatterChart(Catalog, replacement, if (loading) emptyList() else settings.recommendations)
    }

    SectionCard("绿色替代推荐") {
        when {
            loading -> InlineLoading("正在按作物与配伍条件计算推荐")
            settings.recommendations.isEmpty() -> Text(
                "当前筛选条件下没有符合要求的材料。", color = LeafMuted, style = MaterialTheme.typography.bodyMedium,
            )
            else -> settings.recommendations.forEach { recommendation -> RecommendationCard(recommendation) }
        }
    }

    SectionCard("材料台账") {
        ExpandableSection("查看全部 ${Catalog.size} 种材料") {
            CatalogSearch(settings.query, vm::searchAdjuvant)
        }
    }
}

@Composable
private fun RecommendationCard(recommendation: AdjuvantRecommendation) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = LeafSurface) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            MaterialHeadline(recommendation.adjuvant)
            Text("绿色替代评分 ${recommendation.suitabilityScore.fmt(1)}",
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = LeafPrimaryDark)
            if (recommendation.ecoScoreReduction != null && recommendation.tensionDiffMnM != null) {
                Text("生态分下降 ${signed(recommendation.ecoScoreReduction)}  ·  表面张力差 ${signed(recommendation.tensionDiffMnM)} mN/m",
                    style = MaterialTheme.typography.labelMedium, color = LeafPrimaryDark)
            }
            Text(recommendation.reason, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        }
    }
}

@Composable
private fun CatalogSearch(query: String, onSearch: (String) -> Unit) {
    val visible = remember(query) {
        val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        Catalog.filter { material ->
            val fields = listOf(material.key, material.nameZh, material.nameEn, material.category,
                material.ecoToxicityTier, material.compatibilityNotes) + material.aliases
            terms.all { term -> fields.any { it.contains(term, ignoreCase = true) } }
        }
    }
    OutlinedTextField(query, onSearch, Modifier.fillMaxWidth().testTag("adjuvant_catalog_search"),
        label = { Text("搜索名称、编号或别名") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }, singleLine = true)
    if (visible.isEmpty()) {
        Text("没有找到匹配材料。", style = MaterialTheme.typography.bodyMedium, color = LeafMuted)
    } else {
        visible.forEachIndexed { index, material ->
            if (index > 0) HorizontalDivider(color = LeafBorder)
            CatalogEntry(material)
        }
    }
}

@Composable
private fun CatalogEntry(material: Adjuvant) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        MaterialHeadline(material)
        Text("${material.nameEn} · ${material.key}", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        Text("HLB ${material.hlb.fmt(1)} · 表面张力 ${material.surfaceTensionMnM.fmt(1)} mN/m · CMC ${material.cmcMgL.fmt(1)} mg/L",
            style = MaterialTheme.typography.bodySmall, color = LeafInk)
        Text("${material.biodegradability} · 参考价 ${material.costCnyPerKg.fmt(1)} 元/kg · 推荐用量 ${material.recommendedDosagePct.fmt(2)}%",
            style = MaterialTheme.typography.bodySmall, color = LeafInk)
        Text(material.compatibilityNotes, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        if (material.aliases.isNotEmpty()) {
            Text(material.aliases.joinToString("、", "别名 "), style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        }
    }
}

@Composable
private fun MaterialHeadline(material: Adjuvant) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(material.nameZh, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = LeafInk)
            Text("${material.category} · 生态分 ${material.ecoScore.fmt(1)}", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
        }
        when (material.ecoToxicityTier) {
            ECO_TIERS[0] -> StatusLabel(material.ecoToxicityTier)
            ECO_TIERS[1] -> StatusLabel(material.ecoToxicityTier, LeafAmber, LeafAmberBg)
            else -> StatusLabel(material.ecoToxicityTier, LeafDanger, LeafDanger.copy(alpha = 0.09f))
        }
    }
}

private fun signed(value: Double): String = if (value > 0) "+${value.fmt(1)}" else value.fmt(1)
