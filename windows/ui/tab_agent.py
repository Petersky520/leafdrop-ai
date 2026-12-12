"""原生实验助手、端点设置与逐项确认。"""

from dataclasses import replace
from functools import partial
import json
from pathlib import Path

from PySide6.QtCore import Qt, Signal, Slot
from PySide6.QtWidgets import (
    QCheckBox, QComboBox, QDialog, QFormLayout, QHBoxLayout, QLineEdit,
    QMessageBox, QPlainTextEdit, QSizePolicy, QVBoxLayout, QWidget,
)

from agent.config_store import AgentConfigStore
from agent.llm_client import CancelToken, HttpClientTransport, LlmClient, redact_secret, validate_config
from agent.models import AgentConfig, ApiProtocol, ChatMessage, ChatRole, PROVIDER_PRESETS
from agent.orchestrator import AgentOrchestrator, export_markdown_summary
from ui.widgets import AsyncTaskRunner, Collapsible, button, card, decimal_input, label, save_with_dialog, scroll_area


PROMPTS = (
    ("跨案例统计", "比较三个案例的接触角分布，各给一个最易铺展的试验编号。"),
    ("动态测量", "加载动态示例，按帧分析，指出变化最大的时段。"),
    ("批量修订", "把小麦案例第 1、2 号试验的田间滞留率分别改成 47.5% 和 65%。"),
    ("组合分析", "先推荐 3 组绿色配方，再跑四策略回测，只说最值得先试的一组和原因。"),
    ("导入与导出", "让我选一张液滴图片，检查拍测质量，再导出润湿报告。"),
)
PROTOCOLS = {ApiProtocol.OPENAI_COMPATIBLE: "OpenAI 兼容", ApiProtocol.GEMINI_NATIVE: "Gemini 原生"}


class AgentSettingsDialog(QDialog):
    """测试连接只使用当前表单，保存成功后才替换会话配置。"""

    def __init__(self, parent):
        super().__init__(parent)
        self.setWindowTitle("API 设置")
        self.resize(550, 500)
        self.store = parent.store
        self.runner = parent.test_runner
        self.config = config = parent.config
        self.token = None
        layout = QVBoxLayout(self)
        self.fields = QWidget()
        form = QFormLayout(self.fields)
        self.preset_combo, self.protocol_combo = QComboBox(), QComboBox()
        for preset in PROVIDER_PRESETS:
            self.preset_combo.addItem(preset.name, preset.id)
        for protocol, name in PROTOCOLS.items():
            self.protocol_combo.addItem(name, protocol.value)
        self.preset_combo.setCurrentIndex(self.preset_combo.findData(config.preset_id))
        self.protocol_combo.setCurrentIndex(self.protocol_combo.findData(config.protocol.value))
        self.url_edit = QLineEdit(config.base_url)
        self.model_edit = QLineEdit(config.model)
        self.key_edit = QLineEdit(config.api_key)
        self.key_edit.setEchoMode(QLineEdit.EchoMode.Password)
        self.visibility_button = button("显示", self._toggle_mask)
        key_row = QHBoxLayout()
        key_row.addWidget(self.key_edit)
        key_row.addWidget(self.visibility_button)
        self.temperature = decimal_input(config.temperature, maximum=2, decimals=2, step=.1)
        self.step_combo = QComboBox()
        for steps in (8, 16, 24):
            self.step_combo.addItem(str(steps), steps)
        self.step_combo.setCurrentIndex(max(0, self.step_combo.findData(config.max_tool_steps)))
        self.read_only = QCheckBox("仅查看已有数据（只读模式）")
        self.read_only.setChecked(config.read_only)
        self.local_http = QCheckBox("允许本机 HTTP（localhost / 127.0.0.1 / 10.0.2.2）")
        self.local_http.setChecked(config.allow_local_http)
        for name, control in (
            ("服务预设", self.preset_combo), ("协议", self.protocol_combo), ("Base URL", self.url_edit),
            ("API Key", key_row), ("Model", self.model_edit), ("温度", self.temperature),
            ("工具步数上限", self.step_combo),
        ):
            form.addRow(name, control)
        form.addRow(self.read_only)
        form.addRow(self.local_http)
        layout.addWidget(self.fields)
        self.status = label("密钥使用当前 Windows 用户的 DPAPI 加密。切换服务后请重新填写密钥。", "notice")
        layout.addWidget(self.status)
        actions = QHBoxLayout()
        self.test_button = button("测试连接", self.test_connection)
        self.save_button = button("保存配置", self.save, primary=True)
        self.cancel_button = button("取消", self.reject)
        actions.addWidget(self.test_button)
        actions.addStretch()
        actions.addWidget(self.cancel_button)
        actions.addWidget(self.save_button)
        layout.addLayout(actions)
        self.preset_combo.currentIndexChanged.connect(self._preset_changed)
        self.runner.succeeded.connect(self._tested)
        self.runner.failed.connect(self._test_error)
        self.runner.finished.connect(self._test_finished)
        self.finished.connect(self.cancel_test)

    def _toggle_mask(self):
        masked = self.key_edit.echoMode() == QLineEdit.EchoMode.Password
        self.key_edit.setEchoMode(QLineEdit.EchoMode.Normal if masked else QLineEdit.EchoMode.Password)
        self.visibility_button.setText("隐藏" if masked else "显示")

    def _preset_changed(self, index):
        preset = PROVIDER_PRESETS[index]
        self.protocol_combo.setCurrentIndex(self.protocol_combo.findData(preset.protocol.value))
        self.url_edit.setText(preset.default_base_url)
        self.model_edit.setText(preset.default_model)
        self.local_http.setChecked(preset.default_allow_local_http)
        self.key_edit.clear()

    def _values(self):
        return AgentConfig(
            preset_id=self.preset_combo.currentData(), protocol=self.protocol_combo.currentData(),
            base_url=self.url_edit.text().strip(), api_key=self.key_edit.text().strip(),
            model=self.model_edit.text().strip(), temperature=self.temperature.value(),
            max_tool_steps=self.step_combo.currentData(), read_only=self.read_only.isChecked(),
            allow_local_http=self.local_http.isChecked(),
        )

    def save(self):
        try:
            config = self._values()
            self.store.save(config)
        except Exception as error:
            message = redact_secret(error, self.key_edit.text())
            alert = QMessageBox(QMessageBox.Icon.Critical, "未保存 API 设置", "", parent=self)
            alert.setTextFormat(Qt.TextFormat.PlainText)
            alert.setText(message)
            alert.exec()
            return
        self.config = config
        self.accept()

    def test_connection(self):
        if self.runner.busy:
            self.cancel_test()
            return
        try:
            config = self._values()
            validate_config(config)
        except ValueError as error:
            self._test_error(str(error))
            return
        self.token = CancelToken()
        self.fields.setEnabled(False)
        self.save_button.setEnabled(False)
        self.test_button.setText("取消测试")
        self.status.setText("正在测试连接…")
        client = LlmClient(HttpClientTransport(timeout=15))
        self.runner.start(partial(client.test_connection, config, self.token))

    @Slot()
    def cancel_test(self):
        if self.token:
            self.token.cancel()
            self.status.setText("已取消连接测试。")

    @Slot(object)
    def _tested(self, result):
        if self.token and not self.token.cancelled:
            self.status.setText(redact_secret(result[1], self.key_edit.text()))

    @Slot(str)
    def _test_error(self, message):
        if not self.token or not self.token.cancelled:
            self.status.setText(redact_secret(message, self.key_edit.text()))

    @Slot()
    def _test_finished(self):
        self.token = None
        self.fields.setEnabled(True)
        self.save_button.setEnabled(True)
        self.test_button.setText("测试连接")


class _PromptEditor(QPlainTextEdit):
    submitted = Signal()

    def keyPressEvent(self, event):
        if (event.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter)
                and not event.modifiers() & Qt.KeyboardModifier.ShiftModifier):
            self.submitted.emit()
        else:
            super().keyPressEvent(event)


class AgentTab(QWidget):
    """窗口持有两个可回收任务，所有消息和工作区状态均在 GUI 线程展示。"""

    status_changed = Signal(str)

    def __init__(self, workspace, config_store=None):
        super().__init__()
        self.orchestrator = AgentOrchestrator(workspace)
        self.store = config_store or AgentConfigStore()
        self.runner, self.test_runner = AsyncTaskRunner(self), AsyncTaskRunner(self)
        self.messages = []
        self.pending = self.token = self.dialog = None
        self.confirmed_demo = None
        self._closing = False
        self.runner.succeeded.connect(self._received)
        self.runner.failed.connect(self._failed)
        self.runner.finished.connect(self._idle)
        self.test_runner.finished.connect(self._sync)
        self.status_changed.connect(self._status_update, Qt.ConnectionType.QueuedConnection)
        layout = QVBoxLayout(self)
        toolbar = QHBoxLayout()
        self.settings_button = button("API 设置", self.open_settings)
        self.config_badge = label("", "notice")
        self.config_badge.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        self.mode_badge = label("", "notice", wrap=False)
        self.export_button = button("导出纪要 (Markdown)", self.export_summary)
        self.clear_button = button("清空对话", self.clear_chat)
        toolbar.addWidget(self.settings_button)
        toolbar.addWidget(self.config_badge, 1)
        for control in (self.mode_badge, self.export_button, self.clear_button):
            toolbar.addWidget(control)
        layout.addLayout(toolbar)

        quick = QHBoxLayout()
        self.quick_buttons = []
        for title, prompt in PROMPTS:
            item = button(title, partial(self.fill_prompt, prompt))
            item.setToolTip(prompt)
            self.quick_buttons.append(item)
            quick.addWidget(item)
        layout.addLayout(quick)

        stream = QWidget()
        self.flow = QVBoxLayout(stream)
        self.flow.setContentsMargins(3, 4, 3, 4)
        self.flow.setAlignment(Qt.AlignmentFlag.AlignTop)
        self.welcome, intro = card("实验助手")
        intro.addWidget(label("从上方选择一个示例问题，或直接输入实验任务。"
                              "发送后，所选模型会收到问题和工具返回的实验数据。原图保留在本机。", "muted"))
        self.flow.addWidget(self.welcome)
        self.scroll = scroll_area(stream)
        layout.addWidget(self.scroll, 1)
        self.confirmation_card, confirm = card()
        self.confirmation_card.setStyleSheet("QFrame#card { border: 2px solid #B45309; background: #FFFBF1; }")
        self.confirm_title = label("", "heading")
        self.confirm_summary = QPlainTextEdit()
        self.confirm_summary.setReadOnly(True)
        self.confirm_summary.setMaximumHeight(106)
        self.confirm_summary.setMinimumHeight(54)
        confirm.addWidget(self.confirm_title)
        confirm.addWidget(self.confirm_summary)
        choices = QHBoxLayout()
        self.approve_button = button("确认执行", partial(self.resolve, True), primary=True)
        self.reject_button = button("拒绝本次", partial(self.resolve, False))
        choices.addStretch()
        choices.addWidget(self.reject_button)
        choices.addWidget(self.approve_button)
        confirm.addLayout(choices)
        layout.addWidget(self.confirmation_card)

        self.input = _PromptEditor()
        self.input.setAccessibleName("向实验助手提问")
        self.input.setPlaceholderText("输入实验问题或操作要求，Enter 发送，Shift+Enter 换行")
        self.input.setFixedHeight(72)
        self.input.submitted.connect(self.send_message)
        layout.addWidget(self.input)
        actions = QHBoxLayout()
        self.status = label("就绪", "muted")
        actions.addWidget(self.status, 1)
        self.stop_button = button("停止", self.stop)
        self.send_button = button("发送", self.send_message, primary=True)
        actions.addWidget(self.stop_button)
        actions.addWidget(self.send_button)
        layout.addLayout(actions)
        try:
            self.config = self.store.load()
        except Exception:
            self.config = AgentConfig()
            self.status.setText("无法读取或解密已保存的配置，请检查 API 设置。")
        self._sync()

    def _safe(self, text):
        return redact_secret(text, self.config.api_key)

    def _sync(self):
        active = self.runner.busy or self.pending is not None
        ready = not active and not self._closing
        self.settings_button.setEnabled(ready and not self.test_runner.busy)
        self.confirmation_card.setVisible(self.pending is not None)
        self.confirmation_card.setEnabled(not self.runner.busy)
        self.stop_button.setEnabled(active and bool(self.token) and not self.token.cancelled)
        for control in (self.input, self.send_button, *self.quick_buttons):
            control.setEnabled(ready)
        self.export_button.setEnabled(bool(self.messages))
        config = self.config
        name = next((p.name for p in PROVIDER_PRESETS if p.id == config.preset_id), "自定义端点")
        self.config_badge.setText(self._safe(f"{name} · {config.model} · {PROTOCOLS[config.protocol]}"))
        self.mode_badge.setText("只读模式：" + ("开启" if config.read_only else "关闭"))

    def open_settings(self):
        dialog = self.dialog = AgentSettingsDialog(self)
        if dialog.exec():
            if self.config != dialog.config:
                self.orchestrator.clear()
            self.config = dialog.config
            self.status.setText("API 配置已保存。")
        self.dialog = None
        dialog.deleteLater()
        self._sync()

    def fill_prompt(self, text):
        self.input.setPlainText(text)
        self.input.setFocus()

    def _add_message(self, message):
        user = message.role == ChatRole.USER
        text = self._safe(message.error or message.content)
        self.messages.append(message)
        self.welcome.hide()
        frame, body = card("你" if user else "AI 助手")
        if user:
            frame.setStyleSheet("QFrame#card { background: #E8F5F1; }")
        content = label(text, "error" if message.error else "")
        content.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        body.addWidget(content)
        if message.tool_calls:
            records = []
            for index, call in enumerate(message.tool_calls, 1):
                state = "成功" if call.succeeded else "未完成"
                records.append(f"{index}. {call.name} · {state} · {call.duration_ms} ms\n"
                               f"参数  {call.arguments_json}\n结果  {call.result_summary}")
            trace = label(self._safe("\n\n".join(records)), "muted")
            trace.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
            body.addWidget(Collapsible(f"查看操作 ({len(records)} 步)", trace))
        self.flow.addWidget(frame)
        bar = self.scroll.verticalScrollBar()
        bar.rangeChanged.connect(self._scroll_latest, Qt.ConnectionType.SingleShotConnection)

    def _scroll_latest(self, minimum, maximum):
        self.scroll.verticalScrollBar().setValue(maximum)

    def send_message(self):
        prompt = self.input.toPlainText().strip()
        if not prompt or self.runner.busy or self.pending or self._closing:
            return
        try:
            validate_config(self.config)
        except ValueError as error:
            self.status.setText(self._safe(f"请检查 API 设置 · {error}"))
            return
        self.input.clear()
        self._add_message(ChatMessage(ChatRole.USER, self._safe(prompt)))
        self.token = CancelToken()
        self.status.setText("正在准备分析…")
        self.runner.start(partial(self.orchestrator.send_message, self.config, prompt,
                                  self.status_changed.emit, self.token))
        self._sync()

    def resolve(self, approved):
        if not self.pending or self.runner.busy or self._closing:
            return
        if approved and self.pending.tool_name == "request_refit_measurement":
            self.confirmed_demo = json.loads(self.pending.arguments_json).get("demo")
        self.pending = None
        self.status.setText("正在执行…" if approved else "已拒绝，本轮后续仅允许查询。")
        self.runner.start(partial(self.orchestrator.resolve_confirmation, approved, self.status_changed.emit))
        self._sync()

    @Slot(str)
    def _status_update(self, text):
        if self.token and not self.token.cancelled:
            self.status.setText(self._safe(text))

    def _received(self, result):
        if not self.token or self.token.cancelled:
            return
        if result.confirmation:
            self.pending = result.confirmation
            self.confirm_title.setText(self._safe(self.pending.title))
            self.confirm_summary.setPlainText(self._safe(self.pending.summary))
            self.status.setText("请核对以上操作，确认后才会执行。")
        if result.message:
            self._add_message(result.message)
            self.status.setText("本轮未完成" if result.message.error else "本轮已结束")
        self._sync()

    def _failed(self, message):
        if self.token and not self.token.cancelled:
            self._add_message(ChatMessage(ChatRole.ASSISTANT, "", error=self._safe(message)))
            self.status.setText("本轮未完成")

    def _idle(self):
        self.confirmed_demo = None
        if not self.pending:
            self.token = None
        self._sync()
        if not self.pending and not self._closing:
            self.input.setFocus()

    def stop(self):
        if self.token:
            self.token.cancel()
        self.orchestrator.cancel_turn()
        self.pending = None
        if not self.runner.busy:
            self.token = None
        if self.messages and self.messages[-1].role == ChatRole.USER:
            self.messages[-1] = replace(self.messages[-1], completed=False)
        self.status.setText("已停止。")
        self._sync()

    def clear_chat(self):
        self.stop()
        self.orchestrator.clear()
        self.messages.clear()
        while self.flow.count() > 1:
            widget = self.flow.takeAt(1).widget()
            widget.hide()
            widget.deleteLater()
        self.confirm_summary.clear()
        self.confirm_title.clear()
        self.input.clear()
        self.welcome.show()
        self.status.setText("已清空对话。")
        self._sync()

    def export_to_path(self, path):
        content = export_markdown_summary(self.messages, self.config.api_key)
        Path(path).write_text(content, encoding="utf-8")

    def export_summary(self):
        save_with_dialog(self, "导出纪要", "LeafDrop_实验纪要.md", "Markdown (*.md)", self.export_to_path)

    def prepare_close(self):
        self._closing = True
        self.stop()
        if self.dialog:
            self.dialog.reject()
