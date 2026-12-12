# LeafDrop AI · Android 1.3.1

LeafDrop AI 是本地优先的叶面润湿测量与绿色农药配方研究助手。应用采用原生 Kotlin、Jetpack Compose Material 3、Canvas 和 CameraX 1.4.2。图像测角、贝叶斯建模、策略回测、双层标定和自包含 HTML/CSV 报告生成全部在设备端本地运行。

`AndroidManifest.xml` 仅为你主动触发 **「AI 助手」** 对话或「测试连接」时声明 `INTERNET` 权限，并配合 `network_security_config.xml` 默认禁止外网明文 HTTP（仅在开启「允许本机 HTTP」开关后允许 `localhost`、`127.0.0.1` 或 `10.0.2.2` 本地调试地址）。API Key 通过 `AndroidKeyStore`（`AES/GCM/NoPadding`）加密保存于应用私有目录，`android:allowBackup="false"` 禁止明文或系统云备份导出。

## 使用流程

| 页面 / 入口 | 功能 |
| --- | --- |
| 拍测 | 首次启动自动测量 108° 对照示例。支持相册图片、视频或相机单拍 / 约 30 秒连拍，360° 自动基线与 4°–32° 俯拍透视校正，支持四种拟合、基线微调、动态曲线、标注图保存与报告分享。 |
| 寻优 | 运行 EHVI-MC 或 ParEGO，查看 Pareto 前沿、25 × 25 响应面、特征重要性，以及含预测均值 ± 1σ 的配方推荐。 |
| 助剂 | 按作物叶面、类别和生态分筛选 32 种材料，选择传统高风险对照后生成绿色替代方案。 |
| 回测 | 在同一案例上运行四策略无泄露回测；田间账本依据等效有效沉积折算减施比例、年净收益和万亩环境减排。 |
| 标定 | 第一层运行 15 组几何靶标标定；第二层录入实体表面对照，输出回归 R² 与 Bland–Altman 一致性图。 |
| AI 助手 | 在顶部栏打开，输入任务或点快捷指令。默认先给短结论，点“查看操作”可核对工具参数与结果。 |

## v1.3.1 聊天键盘修复

修复了点击 AI 助手输入框后页面空白的问题。输入栏固定在键盘上方，消息列表可独立滚动。发送后自动收起键盘，可再次点击继续追问。键盘弹出且可用高度不足 360 dp 时，暂时隐藏工具栏和快捷提问，收起键盘后恢复。

## v1.3.0 实验助手

在「AI 助手 → API 设置」选择支持工具调用的服务。支持 OpenAI 兼容协议和 Gemini 原生协议。默认开放 21 个工具，每次任务最多调用 8 步，也可选择 16 或 24 步。简单问题默认一句，分析尽量用 2–3 句、80 字以内。需要更多信息时可说“展开依据”或“列出全部”，字数由模型遵循提示控制。

| 想做什么 | 可以这样说 |
| --- | --- |
| 跨案例统计 | 比较三个案例的接触角分布，各给一个最易铺展的试验编号。 |
| 动态测量 | 加载动态示例，按帧分析，指出变化最大的时段。 |
| 批量修订 | 把小麦案例第 1、2 号试验的田间滞留率分别改成 47.5% 和 65%。 |
| 组合分析 | 先推荐 3 组绿色配方，再跑四策略回测，只说最值得先试的一组和原因。 |
| 导入与导出 | 让我选一张液滴图片，检查拍测质量，再导出润湿报告。 |

上述数值为演示。真实试验请替换为自己的读数。带写入的演示可在确认卡片中拒绝。

### 权限与数据范围

- **只读**。打开「仅查看已有数据」后，应用只允许 7 个查询工具。可查三个案例及各自导入、追加的数据，按编号、材料和来源筛选或分页。可查看拍测结果、动态帧、轮廓坐标、标定、寻优、响应面、回测曲线与轨迹、账本和完整材料台账。几何标定仅能查看已有结果。
- **计算与页面设置**。默认模式下可直接运行寻优、回测、账本与几何标定，调整响应面和助剂筛选。结果同步到相应页面，随原有页面生命周期更新。内置物性台账和作物档案只读。
- **确认后执行**。切换案例、追加拍测、批量增改删试验、恢复案例、增改删或重置标定配对、重新拟合、导入和导出均显示确认卡。单批 1–20 条试验一起校验和保存，保留原始来源并标注修订。拒绝后本轮只允许读取。不同工具分步执行，拒绝后续步骤不会撤回之前已保存的修改。
- **文件**。用户通过系统选择器提供图片、视频、CSV 或指定导出位置。CSV 替换当前案例，需要匹配字段。相机由用户手动拍摄。助手不能指定本机路径、修改 API 配置或自动分享文件。
- **隐私**。模型服务会收到问题、最近最多 6 轮问答以及本轮工具返回的相关实验数据，包括所查明细和备注。原始图片、视频和生成的文件留在本机。真实数据请使用可信服务。清空聊天会清除本地会话，不能撤回已发给服务商的数据。

点击顶部**案例仓库横幅**可切换标准案例、导入 CSV、预览、导出或还原。CSV 支持 UTF-8（含 BOM）及 GB18030／GBK。可选列 `field_retention_pct` 接受空值或大于 0 且不超过 100 的数值，用于田间滞留率预填。PNG 可存至 `Pictures/LeafDropAI`，CSV、HTML 和 Markdown 纪要可分享或经系统文件选择器另存。相机模式需要相机权限，Android 8–9 保存到公共相册时会请求存储写入权限。

内置配方表为演示数据。查看案例的数据声明、试验来源以及目标估算标记后，再将研究结果用于实际试验设计。

## v1.1.0 智能拍测

- **360° 全方向自动基线**支持横拍、竖拍和倒拍。拍摄后自动扶正叶面并显示纠偏角和基线置信度。可用「斜拍示例 · 35°」体验，基线滑块收在默认折叠的高级微调区。
- **俯拍透视校正**使用相机姿态，在 4°–32° 俯拍区间按球冠模型校正。标注结果与 HTML 报告保留校正前的表观角和使用的俯角。相册图片只在轮廓支持可靠估计时应用校正。
- **顶视铺展参考**在大角度俯拍或无叶面基线的图中显示液滴的等效铺展直径和覆盖面积。需要精确接触角时，把镜头降至接近叶面平视（俯角 ≤ 25°）。顶视参考无法写入配方表的接触角字段。

## 50–150 元便携搭配

| 配件 | 预算（元） |
| --- | ---: |
| 手机夹、桌面小三脚架或可调滑轨 | 15–35 |
| 夹式微距镜头 | 10–30 |
| USB LED 背光板及磨砂扩散片 | 10–25 |
| 微量进样针或移液器、吸头 | 10–45 |
| 载玻片、叶片夹及简易水平尺 | 5–15 |

复用手机。固定完整叶片并调平底座，让镜头与叶面平行。用扩散背光照亮液滴剪影，保证两侧接触点清晰可见。对照和处理组统一滴液体积与读数时刻。动态测量从落滴时开始。应用内「指南」提供拍照口诀和核心公式。

## 构建

需要 Microsoft JDK 17、Android SDK Platform 36 及 Build Tools 36.0.0，支持 Android 8.0（API 26）及以上。通过 Android Studio 创建 `local.properties`，或在本地填写 SDK 路径（例如 `sdk.dir=C:/Android/Sdk`）。

Release 签名读取根目录的 `keystore.properties`，其中包含 `storeFile=packaging/leafdrop-release.jks`、`keyAlias=leafdrop`、`storePassword` 和 `keyPassword`。构建机器保管配置和密钥库。需要复现同一签名或升级已安装的 Release 时，使用本次交付对应的密钥库。

```powershell
$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-17.0.20.101-hotspot'
.\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --info
```

如 JDK 在中文路径上报 `@argfile` 编码错误，从项目根目录运行以下命令，任选空闲 ASCII 盘符。

```powershell
subst L: (Get-Location).Path
try {
    Push-Location L:\
    try {
        .\gradlew.bat testDebugUnitTest assembleDebug assembleRelease --info
        if ($LASTEXITCODE -ne 0) { throw 'Gradle 构建失败' }
    } finally {
        Pop-Location
    }
} finally {
    subst L: /D
}
```

Debug 产物位于 `app/build/outputs/apk/debug/app-debug.apk`，Release 产物位于 `app/build/outputs/apk/release/app-release.apk`。

## 安装与核验

```powershell
$apk = 'dist\LeafDropAI_v1.3.1_android.apk'
$androidSdk = "$env:LOCALAPPDATA\Android\Sdk"
& "$androidSdk\platform-tools\adb.exe" install -r $apk
& "$androidSdk\build-tools\36.1.0\apksigner.bat" verify --print-certs $apk
(Get-FileHash -Algorithm SHA256 $apk).Hash.ToLowerInvariant()
Get-Content "$apk.sha256"
```

核对输出散列与 `LeafDropAI_v1.3.1_android.apk.sha256`。同包名安装包的签名必须与设备中已安装版本匹配，才能保留数据并覆盖安装。
