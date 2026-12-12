# LeafDrop AI

简体中文 · [English](README.en.md)

**LeafDrop AI v1.6.0** 是一款用于叶面润湿性测量与绿色农药配方研究的工具。你可以从液滴侧视照片测量接触角，用视频观察铺展过程，再结合实验数据筛选助剂、优化配方并比较不同试验策略。

| 平台 | 技术栈 | 使用与构建指南 |
| --- | --- | --- |
| Windows 桌面端 | Python 3.12、PySide6（Qt 6）、Matplotlib、OpenCV | [Windows 指南](windows/README.md) |
| Android 移动端 | Kotlin、Jetpack Compose、CameraX、Canvas | [Android 指南](android/README.md) |

测量、筛选、寻优、回测和标定均可离线完成。使用可选的 AI 助手提问或测试连接时，应用会向你配置的模型服务发送请求。

需要在 Codex、Antigravity 或 DeepSeek Harness 中使用这些分析工具？请查看配套的 [LeafDrop AI Agent Skill](https://github.com/Petersky520/leafdrop-ai-skill)。其中的离线命令行工具仅依赖 NumPy 和 Pillow。

## 拍测叶面雾滴

[下载 0.1.0 发布包](https://github.com/Petersky520/leafdrop-ai/releases/tag/0.1.0)（Windows 64 位及 Android，应用内版本均为 v1.6.0）。

手机进入「拍测 → 实时相机 → 单拍即测」，也可从相册选图。Windows 按 Ctrl+1 打开照片或用 USB 摄像头抓拍。绿叶照片在原页显示候选数、投影覆盖率、密度、尺寸分布与九格差异。侧视剪影沿用测角流程。若识别有误，可在拍摄前指定分析类型。

请复核高光、叶脉和重叠叶片造成的误检。换算实际尺寸需要标尺，投影覆盖率不能直接推算滞留量或药效。支持离线导出 HTML 图文报告，也可让已配置的 AI 助手解读统计摘要。

## 从一张液滴照片开始

1. **拍摄侧视图。** 固定叶片，使用均匀背光，让液滴轮廓和叶面基线清晰可见。首次使用也可以直接加载内置示例。
2. **复核基线与轮廓。** 应用能自动扶正横拍、竖拍和倒拍图像。检查拟合线是否贴合液滴边缘，必要时微调基线。
3. **查看测量结果。** 单张照片可用于测量接触角，图像序列或视频可用于绘制动态铺展曲线。

> **拍摄角度会影响结果。** 建议优先平视拍摄。相机向下俯拍 4°–32° 时，可用球冠模型校正透视偏差。俯角超过 32° 或只能识别顶视轮廓时，应用仅报告铺展尺寸，不向配方表写入接触角。

## 主要功能

- **接触角测量**支持亚像素轮廓提取，以及椭圆切线、Taubin 圆拟合、θ/2 高宽法和局部多项式四种方法。
- **绿色助剂筛选**结合不同作物的叶面润湿特征，对候选替代材料排序。内置 32 种助剂与壁材，其中包括 5 种高风险传统对照材料。
- **多目标贝叶斯优化**使用高斯过程模型，支持 EHVI-MC 和 ParEGO，可查看 Pareto 前沿与响应面。
- **策略回测**按试验顺序比较多目标贝叶斯优化、响应面法、单因素法与随机搜索。等效沉积账本可用于估算不同情景下的减施潜力。
- **测量标定**分别展示 15 个合成几何靶标的误差，以及实物测量与仪器配对结果的 Bland–Altman 一致性分析。
- **AI 助手**支持 OpenAI 兼容协议和 Gemini 原生协议，提供 21 个分析工具。修改数据前需明确确认。Windows 使用 DPAPI 保护密钥，Android 使用 AndroidKeyStore 与 AES-GCM。
- **报告导出**支持独立 HTML 报告、CSV、Excel 和 Markdown，并对 HTML 内容和电子表格公式注入风险进行防护。

> 内置配方表用于演示。得出研究结论前，请换用真实实验数据。合成靶标的几何误差不能代表实物测角精度。

## 从源码运行

以下两组 PowerShell 命令均从仓库根目录开始执行。

### Windows

准备 Python 3.12，创建虚拟环境并启动桌面应用。

```powershell
cd windows
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe desktop_app.py
```

关闭应用后，在同一目录运行六个模块的离屏冒烟测试和完整测试套件。

```powershell
.\.venv\Scripts\python.exe desktop_app.py --smoke-test
.\.venv\Scripts\python.exe -m pytest tests -q
```

构建安装包还需 Inno Setup 6 和独立版 CPython 3.12。按 [Windows 指南](windows/README.md) 准备好环境后执行下列命令。

```powershell
.\.venv\Scripts\python.exe packaging/build_installer.py
```

### Android

应用支持 Android 8.0（API 26）及以上版本。准备 Microsoft JDK 17、Android SDK Platform 36 和 Build Tools 36.0.0，在 `android/local.properties` 中配置 SDK 路径，再运行单元测试并构建调试版 APK。

```powershell
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
```

发布版从本地 `keystore.properties` 读取签名配置，详见 [Android 指南](android/README.md)。仓库不包含签名密钥、本地配置、虚拟环境、安装包或 APK。
