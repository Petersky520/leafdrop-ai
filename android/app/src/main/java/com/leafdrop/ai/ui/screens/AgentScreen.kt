package com.leafdrop.ai.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.leafdrop.ai.ExportDestination
import com.leafdrop.ai.ExportKind
import com.leafdrop.ai.LeafDropState
import com.leafdrop.ai.LeafDropViewModel
import com.leafdrop.ai.Work
import com.leafdrop.ai.agent.AgentConfig
import com.leafdrop.ai.agent.AgentUiState
import com.leafdrop.ai.agent.ApiProtocol
import com.leafdrop.ai.agent.ChatMessage
import com.leafdrop.ai.agent.ChatRole
import com.leafdrop.ai.agent.PROVIDER_PRESETS
import com.leafdrop.ai.agent.PendingConfirmation
import com.leafdrop.ai.agent.ProviderPreset
import com.leafdrop.ai.ui.theme.*

private val readPrompts = listOf(
    "分析当前配方" to "简要分析当前配方表，指出最值得关注的一组试验和原因。",
    "对比三个案例" to "比较三个案例的接触角分布，区分不同单位的主性能。",
    "雾滴全分析" to com.leafdrop.ai.agent.SPRAY_REQUEST,
    "检查拍测质量" to "检查这次拍测质量，有动态曲线时一并解读。",
    "找绿色替代品" to "找 NP-10 的绿色替代品。",
    "核对标定" to "检查标定误差，区分示例与新增配对。",
)

private val actionPrompts = listOf(
    "寻优并回测" to "为当前案例推荐 3 组绿色配方，跑四策略回测，简述最值得先试的一组和依据。",
    "写回拍测" to "将当前拍测追加到配方表。缺配方参数时先问我。",
    "测算万亩收益" to "按当前账本参数测算一万亩的年净收益，标清假设。",
    "导入并分析" to "我要选择一张液滴图片，导入后分析拍测质量。",
    "导出综合报告" to "把当前案例和已有分析结果另存为综合 HTML 报告。",
)

@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun AgentScreen(state: LeafDropState, vm: LeafDropViewModel, snackbar: SnackbarHostState, onClose: () -> Unit) {
    val agent = state.agent
    var settings by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf("") }
    var exportMenu by remember { mutableStateOf(false) }
    val ready = Work.RESTORE !in state.busy
    val needsKey = agent.config.requiresApiKey && agent.config.apiKey.isBlank()
    val canSend = ready && !agent.running && !needsKey
    val listState = rememberLazyListState()
    val count = agent.messages.size + if (agent.pendingConfirmation != null) 1 else 0

    fun openSettings() {
        vm.resetAgentConnectionStatus()
        settings = true
    }

    LaunchedEffect(count, agent.pendingConfirmation?.id) {
        if (count > 0) listState.scrollToItem(count - 1)
    }

    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun dismissKeyboard() {
        focus.clearFocus()
        keyboard?.hide()
    }
    fun close() {
        dismissKeyboard()
        onClose()
    }
    BackHandler(enabled = !settings, onBack = ::close)

    // safeDrawing already includes the IME. Consume it once at the window boundary,
    // then measure the composer before giving the remaining height to the chat list.
    BoxWithConstraints(
        Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }
            .background(LeafPrimaryDark).statusBarsPadding()
            .background(LeafSurface).windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        val compact = maxHeight < 360.dp && WindowInsets.isImeVisible
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = LeafSurface,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { if (!settings) SnackbarHost(snackbar) },
            bottomBar = {
                Column {
                    if (agent.running || agent.statusText != null) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) {
                                val status = agent.statusText.orEmpty()
                                if (agent.running && agent.pendingConfirmation == null) InlineLoading(status)
                                else Text(status, style = MaterialTheme.typography.bodySmall, color = LeafMuted)
                            }
                            if (agent.running) {
                                TextButton(onClick = vm::stopAgent, modifier = Modifier.testTag("agent-stop")) { Text("停止") }
                            }
                        }
                    }
                    Surface(color = Color.White, tonalElevation = 1.dp) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f).testTag("agent-input"),
                                maxLines = if (compact) 2 else 4, placeholder = { Text(if (agent.config.readOnly) "查询实验数据" else "提问或描述要做的事") },
                            )
                            FilledIconButton(onClick = {
                                dismissKeyboard()
                                vm.sendAgentMessage(input)
                                input = ""
                            },
                                enabled = canSend && input.isNotBlank(), modifier = Modifier.testTag("agent-send")) {
                                Icon(Icons.AutoMirrored.Filled.Send, "发送")
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                Surface(color = Color.White) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("AI 分析助手", Modifier.weight(1f), color = LeafPrimaryDark,
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                            IconButton(onClick = ::close, modifier = Modifier.testTag("agent-close")) {
                                Icon(Icons.Default.Close, "关闭")
                            }
                        }
                        if (!compact) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = ::openSettings, enabled = ready && !agent.running && !agent.savingConfig,
                                modifier = Modifier.testTag("agent-settings")) { Text("API 设置") }
                            Box {
                                TextButton(onClick = { exportMenu = true },
                                    enabled = agent.messages.isNotEmpty() && Work.EXPORT !in state.busy,
                                    modifier = Modifier.testTag("agent-export")) { Text("导出") }
                                DropdownMenu(exportMenu, { exportMenu = false }) {
                                    DropdownMenuItem(text = { Text("分享 Markdown") }, onClick = {
                                        exportMenu = false
                                        vm.export(ExportKind.AGENT_REPORT_MD, ExportDestination.SHARE)
                                    })
                                    DropdownMenuItem(text = { Text("另存为文件") }, onClick = {
                                        exportMenu = false
                                        vm.export(ExportKind.AGENT_REPORT_MD, ExportDestination.DOCUMENT)
                                    })
                                }
                            }
                            TextButton(onClick = vm::clearAgentChat, enabled = !agent.running && agent.messages.isNotEmpty(),
                                modifier = Modifier.testTag("agent-clear")) { Text("清空") }
                        }
                    }
                }
                if (!compact) Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    val prompts = if (agent.config.readOnly) readPrompts
                        else readPrompts.take(1) + actionPrompts.take(1) + readPrompts.drop(1) + actionPrompts.drop(1)
                    prompts.forEach { (label, prompt) ->
                        SuggestionChip(onClick = { vm.sendAgentMessage(prompt) }, label = { Text(label) }, enabled = canSend)
                    }
                }
                SelectionContainer(Modifier.weight(1f)) {
                    LazyColumn(
                        state = listState, modifier = Modifier.fillMaxSize().testTag("agent-messages"),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (agent.messages.isEmpty()) {
                            item("intro") {
                                Column {
                                    if (ready && needsKey) {
                                        SectionCard("连接模型服务") {
                                            Text("填写所选服务的 API Key 后即可分析当前工作区。", style = MaterialTheme.typography.bodySmall)
                                            Button(onClick = ::openSettings) { Text("去配置 API") }
                                        }
                                    }
                                    Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(if (agent.config.readOnly) "只读模式" else "可查询、计算和修改实验记录",
                                            color = LeafPrimaryDark, style = MaterialTheme.typography.titleSmall)
                                        Text("提问和查询结果会发给所选模型，原图留在本机。" +
                                            if (agent.config.readOnly) "" else "写入前可核对每项变化。",
                                            color = LeafMuted, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        items(agent.messages, key = { it.id }) { ChatBubble(it) }
                        agent.pendingConfirmation?.let { confirmation ->
                            item(confirmation.id) {
                                ConfirmationCard(confirmation) { approved ->
                                    vm.resolveAgentConfirmation(approved, confirmation.id)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (settings) AgentSettingsDialog(agent, vm, snackbar) { settings = false }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
    val user = message.role == ChatRole.USER
    Card(
        shape = RoundedCornerShape(15.dp),
        colors = CardDefaults.cardColors(containerColor = if (user) LeafContainer else Color.White, contentColor = LeafInk),
    ) {
        Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(if (user) "你" else "AI 分析助手", color = LeafPrimaryDark, style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold)
            if (message.content.isNotBlank()) Text(message.content, style = MaterialTheme.typography.bodyMedium)
            message.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (message.toolCalls.isNotEmpty()) {
                val failed = message.toolCalls.count { !it.succeeded }
                val label = "查看 ${message.toolCalls.size} 步操作" + if (failed > 0) " · $failed 步未完成" else ""
                ExpandableSection(label) {
                    message.toolCalls.forEach { call ->
                        Text((if (call.succeeded) "✓ " else "× ") + call.resultSummary, style = MaterialTheme.typography.bodySmall)
                        Text("${call.name} · ${call.durationMs} ms\n${call.argumentsJson}",
                            color = LeafMuted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmationCard(pending: PendingConfirmation, resolve: (Boolean) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFE8B9), contentColor = Color(0xFF573800))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(pending.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(pending.summary, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { resolve(true) }, modifier = Modifier.testTag("agent-confirm-action")) { Text("确认执行") }
                OutlinedButton(onClick = { resolve(false) }, modifier = Modifier.testTag("agent-reject-action")) { Text("拒绝") }
            }
        }
    }
}

private val AgentConfigSaver = listSaver<AgentConfig, Any>(
    save = {
        listOf(
            it.presetId, it.protocol.name, it.baseUrl, it.apiKey,
            it.model, it.temperature, it.maxToolSteps, it.allowLocalHttp, it.readOnly,
        )
    },
    restore = { values ->
        AgentConfig(
            presetId = values[0] as String,
            protocol = ApiProtocol.valueOf(values[1] as String),
            baseUrl = values[2] as String,
            apiKey = values[3] as String,
            model = values[4] as String,
            temperature = values[5] as Double,
            maxToolSteps = values[6] as Int,
            allowLocalHttp = values[7] as Boolean,
            readOnly = values.getOrNull(8) as? Boolean ?: false,
        )
    },
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun AgentSettingsDialog(agent: AgentUiState, vm: LeafDropViewModel, snackbar: SnackbarHostState, onClose: () -> Unit) {
    var draft by rememberSaveable(agent.config, stateSaver = AgentConfigSaver) { mutableStateOf(agent.config) }
    var showKey by rememberSaveable { mutableStateOf(false) }
    val busy = agent.testingConnection || agent.savingConfig
    val preset = PROVIDER_PRESETS.find { it.id == draft.presetId } ?: PROVIDER_PRESETS.last()

    fun update(value: AgentConfig) {
        if (!busy) {
            draft = value
            vm.resetAgentConnectionStatus()
        }
    }

    fun pick(option: ProviderPreset) {
        if (option.id == preset.id) return
        showKey = false
        update(draft.copy(presetId = option.id, protocol = option.protocol, baseUrl = option.defaultBaseUrl,
            model = option.defaultModel, apiKey = "", allowLocalHttp = option.defaultAllowLocalHttp))
    }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.imePadding().padding(14.dp).widthIn(max = 490.dp).fillMaxWidth().heightIn(max = 690.dp)
                .semantics { testTagsAsResourceId = true },
            shape = RoundedCornerShape(22.dp), color = LeafSurface,
        ) {
            Box {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("API 设置", style = MaterialTheme.typography.titleLarge, color = LeafPrimaryDark)
                    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        ChoiceButton("服务预设", if (busy) emptyList() else PROVIDER_PRESETS, preset, ::pick,
                            buttonModifier = Modifier.testTag("agent-preset-selector")) { it.name }
                        ChoiceButton("协议", if (busy) emptyList() else ApiProtocol.entries, draft.protocol, {
                            update(draft.copy(protocol = it))
                        }, buttonModifier = Modifier.testTag("agent-protocol-selector")) { it.label }
                        OutlinedTextField(draft.baseUrl, { update(draft.copy(baseUrl = it)) },
                            Modifier.fillMaxWidth().testTag("agent-base-url"), label = { Text("Base URL") },
                            enabled = !busy, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                        OutlinedTextField(draft.apiKey, { update(draft.copy(apiKey = it)) },
                            Modifier.fillMaxWidth().testTag("agent-api-key"), label = { Text("API Key") },
                            enabled = !busy, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showKey = !showKey }) {
                                    Icon(if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                        if (showKey) "隐藏 API Key" else "显示 API Key")
                                }
                            })
                        OutlinedTextField(draft.model, { update(draft.copy(model = it)) },
                            Modifier.fillMaxWidth().testTag("agent-model"), label = { Text("模型名") },
                            enabled = !busy, singleLine = true)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("允许本机 HTTP（localhost / 10.0.2.2）", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Switch(checked = draft.allowLocalHttp, onCheckedChange = { update(draft.copy(allowLocalHttp = it)) },
                                enabled = !busy, modifier = Modifier.testTag("agent-allow-local-http"))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("仅查看已有数据", style = MaterialTheme.typography.bodyMedium)
                                Text("开启后禁止修改、重算和导出", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
                            }
                            Switch(checked = draft.readOnly, enabled = !busy, modifier = Modifier.testTag("agent-read-only"),
                                onCheckedChange = { update(draft.copy(readOnly = it)) })
                        }
                        ChoiceButton("单次任务工具调用上限", if (busy) emptyList() else listOf(8, 16, 24), draft.maxToolSteps,
                            { update(draft.copy(maxToolSteps = it)) }) { "$it 步" }
                        Text("模型会收到问题和所查实验数据。请选用可信服务。", style = MaterialTheme.typography.bodySmall, color = LeafMuted)
                        if (agent.testingConnection) InlineLoading("正在测试连接")
                        if (agent.savingConfig) InlineLoading("正在加密保存配置")
                        agent.connectionStatus?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall,
                                color = if (it.startsWith("连接成功")) LeafPrimaryDark else MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = onClose, enabled = !busy, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("取消") }
                        OutlinedButton(onClick = { vm.testAgentConnection(draft) }, enabled = !busy,
                            contentPadding = PaddingValues(horizontal = 10.dp), modifier = Modifier.testTag("agent-test-connection")) {
                            Text("测试连接", maxLines = 1)
                        }
                        Button(onClick = { vm.saveAgentConfig(draft, onSaved = onClose) }, enabled = !busy && !agent.running,
                            contentPadding = PaddingValues(horizontal = 10.dp), modifier = Modifier.testTag("agent-save-config")) {
                            Text("保存配置", maxLines = 1)
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}
