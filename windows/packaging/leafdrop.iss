#define MyAppName "LeafDrop AI"
#define MyAppVersion "1.6.0"
#define MyAppPublisher "LeafDrop AI Team"
#define MyAppExeName "LeafDropAI.exe"

[Setup]
AppId={{7E29C4D1-8A6B-4E93-B5F2-19D84C72E301}}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
DefaultDirName={autopf}\LeafDropAI
DefaultGroupName=LeafDrop AI
DisableProgramGroupPage=yes
DisableWelcomePage=no
OutputDir=..\dist
OutputBaseFilename=LeafDropAI_Setup_v1.6.0_win64
SetupIconFile=assets\leafdrop.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
VersionInfoDescription=LeafDrop AI 原生 Windows 桌面应用
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern

[Languages]
Name: "chinesesimplified"; MessagesFile: "compiler:Default.isl"

[LangOptions]
LanguageName=简体中文
LanguageID=$0804
LanguageCodePage=936

[Messages]
SetupAppTitle=安装程序
SetupWindowTitle=安装 %1
UninstallAppTitle=卸载程序
UninstallAppFullTitle=卸载 %1
InformationTitle=信息
ConfirmTitle=确认
ErrorTitle=错误

SetupLdrStartupMessage=即将安装 %1。是否继续？
LdrCannotCreateTemp=无法创建临时文件，安装已中止
LdrCannotExecTemp=无法运行临时目录中的文件，安装已中止
HelpTextNote=
LastErrorMessage=%1。%n%n错误 %2：%3
SetupFileMissing=安装目录中缺少文件 %1。请修复此问题或获取新的安装包。
SetupFileCorrupt=安装文件已损坏。请获取新的安装包。
SetupFileCorruptOrWrongVer=安装文件已损坏或与此安装程序的版本不兼容。请修复此问题或获取新的安装包。
InvalidParameter=命令行参数无效：%n%n%1
SetupAlreadyRunning=安装程序已在运行。
WindowsVersionNotSupported=此程序不支持当前的 Windows 版本。
WindowsServicePackRequired=此程序需要 %1 Service Pack %2 或更高版本。
NotOnThisPlatform=此程序无法在 %1 上运行。
OnlyOnThisPlatform=此程序只能在 %1 上运行。
OnlyOnTheseArchitectures=此程序只能安装在支持以下处理器架构的 Windows 版本上：%n%n%1
WinVersionTooLowError=此程序需要 %1 版本 %2 或更高版本。
WinVersionTooHighError=此程序无法安装在 %1 版本 %2 或更高版本上。
AdminPrivilegesRequired=安装此程序需要管理员权限。
PowerUserPrivilegesRequired=安装此程序需要管理员或高级用户权限。
SetupAppRunningError=检测到 %1 正在运行。%n%n请关闭所有实例，然后单击“确定”继续。单击“取消”可退出安装。
UninstallAppRunningError=检测到 %1 正在运行。%n%n请关闭所有实例，然后单击“确定”继续。单击“取消”可退出卸载。

PrivilegesRequiredOverrideTitle=选择安装范围
PrivilegesRequiredOverrideInstruction=选择安装范围
PrivilegesRequiredOverrideText1=可以为所有用户安装 %1（需要管理员权限），也可以只为当前用户安装。
PrivilegesRequiredOverrideText2=可以只为当前用户安装 %1，也可以为所有用户安装（需要管理员权限）。
PrivilegesRequiredOverrideAllUsers=为所有用户安装(&A)
PrivilegesRequiredOverrideAllUsersRecommended=为所有用户安装（推荐）(&A)
PrivilegesRequiredOverrideCurrentUser=只为当前用户安装(&M)
PrivilegesRequiredOverrideCurrentUserRecommended=只为当前用户安装（推荐）(&M)

ErrorCreatingDir=无法创建文件夹“%1”
ErrorTooManyFilesInDir=文件夹“%1”中的文件过多，无法创建新文件
ExitSetupTitle=退出安装向导
ExitSetupMessage=安装尚未完成。您可以稍后重新运行安装程序。%n%n确定要退出安装向导吗？
AboutSetupMenuItem=关于安装程序(&A)…
AboutSetupTitle=关于安装程序
AboutSetupMessage=%1 版本 %2%n%3%n%n%1 主页：%n%4
AboutSetupNote=
TranslatorNote=

ButtonBack=< 上一步(&B)
ButtonNext=下一步(&N) >
ButtonInstall=安装(&I)
ButtonOK=确定
ButtonCancel=取消
ButtonYes=是(&Y)
ButtonYesToAll=全部选是(&A)
ButtonNo=否(&N)
ButtonNoToAll=全部选否(&O)
ButtonFinish=完成(&F)
ButtonBrowse=浏览(&B)…
ButtonWizardBrowse=浏览(&R)…
ButtonNewFolder=新建文件夹(&M)
SelectLanguageTitle=选择安装语言
SelectLanguageLabel=请选择安装过程中使用的语言。

ClickNext=单击“下一步”继续，或单击“取消”退出安装。
BeveledLabel=
BrowseDialogTitle=浏览文件夹
BrowseDialogLabel=在列表中选择文件夹，然后单击“确定”。
NewFolderName=新建文件夹
WelcomeLabel1=欢迎使用 [name] 安装向导
WelcomeLabel2=此向导将在您的电脑上安装 [name/ver] 原生 Windows 桌面应用。

WizardPassword=输入密码
PasswordLabel1=此安装包受密码保护。
PasswordLabel3=请输入密码，然后单击“下一步”继续。密码区分大小写。
PasswordEditLabel=密码(&P)：
IncorrectPassword=密码错误。请重试。
WizardLicense=许可协议
LicenseLabel=继续前，请阅读以下重要信息。
LicenseLabel3=请阅读以下许可协议。您须接受协议条款才能继续安装。
LicenseAccepted=我接受协议(&A)
LicenseNotAccepted=我不接受协议(&D)
WizardInfoBefore=安装前信息
InfoBeforeLabel=继续前，请阅读以下重要信息。
InfoBeforeClickLabel=准备就绪后，单击“下一步”继续。
WizardInfoAfter=安装后信息
InfoAfterLabel=继续前，请阅读以下重要信息。
InfoAfterClickLabel=准备就绪后，单击“下一步”继续。
WizardUserInfo=用户信息
UserInfoDesc=请填写用户信息。
UserInfoName=用户名(&U)：
UserInfoOrg=组织(&O)：
UserInfoSerial=序列号(&S)：
UserInfoNameRequired=请输入用户名。

WizardSelectDir=选择安装位置
SelectDirDesc=您希望将 [name] 安装在哪里？
SelectDirLabel3=安装程序将把 [name] 安装到以下文件夹。
SelectDirBrowseLabel=单击“下一步”继续。要更换位置，请单击“浏览”。
DiskSpaceGBLabel=至少需要 [gb] GB 可用磁盘空间。
DiskSpaceMBLabel=至少需要 [mb] MB 可用磁盘空间。
CannotInstallToNetworkDrive=无法安装到网络驱动器。
CannotInstallToUNCPath=无法安装到 UNC 路径。
InvalidPath=请输入带驱动器号的完整路径或 UNC 路径，例如：%n%nC:\APP%n%n\\server\share
InvalidDrive=所选驱动器或 UNC 共享不存在或无法访问。请选择其他位置。
DiskSpaceWarningTitle=磁盘空间不足
DiskSpaceWarning=安装需要至少 %1 KB 可用空间，但所选驱动器只有 %2 KB 可用。%n%n是否仍要继续？
DirNameTooLong=文件夹名称或路径过长。
InvalidDirName=文件夹名称无效。
BadDirName32=文件夹名称不得包含以下字符：%n%n%1
DirExistsTitle=文件夹已存在
DirExists=文件夹 %n%n%1%n%n 已存在。是否继续安装到该文件夹？
DirDoesntExistTitle=文件夹不存在
DirDoesntExist=文件夹 %n%n%1%n%n 不存在。是否创建该文件夹？

WizardSelectComponents=选择组件
SelectComponentsDesc=您希望安装哪些组件？
SelectComponentsLabel2=勾选要安装的组件，清除其余选项，然后单击“下一步”。
FullInstallation=完整安装
CompactInstallation=最小安装
CustomInstallation=自定义安装
NoUninstallWarningTitle=组件已安装
NoUninstallWarning=检测到以下组件已安装：%n%n%1%n%n取消勾选不会卸载这些组件。是否继续？
ComponentSize1=%1 KB
ComponentSize2=%1 MB
ComponentsDiskSpaceGBLabel=当前选择至少需要 [gb] GB 可用磁盘空间。
ComponentsDiskSpaceMBLabel=当前选择至少需要 [mb] MB 可用磁盘空间。
WizardSelectTasks=选择附加任务
SelectTasksDesc=您希望执行哪些附加任务？
SelectTasksLabel2=选择安装 [name] 时要执行的任务，然后单击“下一步”。
WizardSelectProgramGroup=选择开始菜单文件夹
SelectStartMenuFolderDesc=您希望将程序快捷方式放在哪里？
SelectStartMenuFolderLabel3=安装程序将在以下开始菜单文件夹中创建快捷方式。
SelectStartMenuFolderBrowseLabel=单击“下一步”继续。要更换文件夹，请单击“浏览”。
MustEnterGroupName=请输入文件夹名称。
GroupNameTooLong=文件夹名称或路径过长。
InvalidGroupName=文件夹名称无效。
BadGroupName=文件夹名称不得包含以下字符：%n%n%1
NoProgramGroupCheck2=不创建开始菜单文件夹(&D)

WizardReady=准备安装
ReadyLabel1=安装程序已准备好在您的电脑上安装 [name]。
ReadyLabel2a=单击“安装”开始。要调整设置，请单击“上一步”。
ReadyLabel2b=单击“安装”开始。
ReadyMemoUserInfo=用户信息：
ReadyMemoDir=安装位置：
ReadyMemoType=安装类型：
ReadyMemoComponents=所选组件：
ReadyMemoGroup=开始菜单文件夹：
ReadyMemoTasks=附加任务：

DownloadingLabel2=正在下载文件…
ButtonStopDownload=停止下载(&S)
StopDownload=确定要停止下载吗？
ErrorDownloadAborted=下载已中止
ErrorDownloadFailed=下载失败：%1 %2
ErrorDownloadSizeFailed=无法获取文件大小：%1 %2
ErrorProgress=进度无效：%1 / %2
ErrorFileSize=文件大小无效：应为 %1，实际为 %2
ExtractingLabel=正在解压文件…
ButtonStopExtraction=停止解压(&S)
StopExtraction=确定要停止解压吗？
ErrorExtractionAborted=解压已中止
ErrorExtractionFailed=解压失败：%1
ArchiveIncorrectPassword=压缩包密码错误
ArchiveIsCorrupted=压缩包已损坏
ArchiveUnsupportedFormat=不支持此压缩格式

WizardPreparing=正在准备安装
PreparingDesc=正在准备在您的电脑上安装 [name]。
PreviousInstallNotCompleted=之前的安装或卸载尚未完成。请重启电脑完成该操作。%n%n重启后，请重新运行此安装程序。
CannotContinue=无法继续安装。请单击“取消”退出。
ApplicationsFound=以下程序正在使用安装时需要更新的文件。建议允许安装程序自动关闭这些程序。
ApplicationsFound2=以下程序正在使用安装时需要更新的文件。建议允许安装程序自动关闭这些程序。安装完成后，安装程序将尝试重新启动这些程序。
CloseApplications=自动关闭这些程序(&A)
DontCloseApplications=不关闭这些程序(&D)
ErrorCloseApplications=安装程序未能关闭所有相关程序。建议先手动关闭占用文件的程序，再继续安装。
PrepareToInstallNeedsRestart=安装前需要重启电脑。重启后，请重新运行此安装程序。%n%n是否立即重启？

WizardInstalling=正在安装
InstallingLabel=正在安装 [name]，请稍候。
FinishedHeadingLabel=[name] 安装完成
FinishedLabelNoIcons=[name] 已成功安装。
FinishedLabel=[name] 已成功安装。双击快捷方式即可打开应用。
ClickFinish=单击“完成”退出安装向导。
FinishedRestartLabel=安装 [name] 需要重启电脑。是否立即重启？
FinishedRestartMessage=安装 [name] 需要重启电脑。%n%n是否立即重启？
ShowReadmeCheck=查看自述文件
YesRadio=立即重启电脑(&Y)
NoRadio=稍后手动重启(&N)
RunEntryExec=运行 %1
RunEntryShellExec=查看 %1

ChangeDiskTitle=需要下一张安装盘
SelectDiskLabel2=请插入安装盘 %1，然后单击“确定”。%n%n如果文件在其他文件夹中，请输入正确路径或单击“浏览”。
PathLabel=路径(&P)：
FileNotInDir2=在“%2”中找不到文件“%1”。请插入正确的安装盘或选择其他文件夹。
SelectDirectoryLabel=请指定下一张安装盘的位置。
SetupAborted=安装未完成。%n%n请修复问题后重新运行安装程序。
AbortRetryIgnoreSelectAction=请选择操作
AbortRetryIgnoreRetry=重试(&T)
AbortRetryIgnoreIgnore=忽略错误并继续(&I)
AbortRetryIgnoreCancel=取消安装
RetryCancelSelectAction=请选择操作
RetryCancelRetry=重试(&T)
RetryCancelCancel=取消

StatusClosingApplications=正在关闭应用…
StatusCreateDirs=正在创建文件夹…
StatusExtractFiles=正在解压文件…
StatusDownloadFiles=正在下载文件…
StatusCreateIcons=正在创建快捷方式…
StatusCreateIniEntries=正在创建 INI 配置项…
StatusCreateRegistryEntries=正在创建注册表项…
StatusRegisterFiles=正在注册文件…
StatusSavingUninstall=正在保存卸载信息…
StatusRunProgram=正在完成安装…
StatusRestartingApplications=正在重新启动应用…
StatusRollback=正在撤销更改…

ErrorInternal2=内部错误：%1
ErrorFunctionFailedNoCode=%1 失败
ErrorFunctionFailed=%1 失败，错误代码 %2
ErrorFunctionFailedWithMessage=%1 失败，错误代码 %2。%n%3
ErrorExecutingProgram=无法运行文件：%n%1
ErrorRegOpenKey=无法打开注册表项：%n%1\%2
ErrorRegCreateKey=无法创建注册表项：%n%1\%2
ErrorRegWriteKey=无法写入注册表项：%n%1\%2
ErrorIniEntry=无法在文件“%1”中创建 INI 配置项。

FileAbortRetryIgnoreSkipNotRecommended=跳过此文件（不推荐）(&S)
FileAbortRetryIgnoreIgnoreNotRecommended=忽略错误并继续（不推荐）(&I)
SourceIsCorrupted=源文件已损坏
SourceDoesntExist=源文件“%1”不存在
SourceVerificationFailed=无法验证源文件：%1
VerificationSignatureDoesntExist=签名文件“%1”不存在
VerificationSignatureInvalid=签名文件“%1”无效
VerificationKeyNotFound=签名文件“%1”使用了未知密钥
VerificationFileNameIncorrect=文件名不正确
VerificationFileTagIncorrect=文件标签不正确
VerificationFileSizeIncorrect=文件大小不正确
VerificationFileHashIncorrect=文件哈希值不正确
ExistingFileReadOnly2=现有文件为只读，无法替换。
ExistingFileReadOnlyRetry=取消只读属性并重试(&R)
ExistingFileReadOnlyKeepExisting=保留现有文件(&K)
ErrorReadingExistingDest=读取现有文件时出错：
FileExistsSelectAction=请选择操作
FileExists2=文件已存在。
FileExistsOverwriteExisting=覆盖现有文件(&O)
FileExistsKeepExisting=保留现有文件(&K)
FileExistsOverwriteOrKeepAll=对接下来的文件冲突执行相同操作(&D)
ExistingFileNewerSelectAction=请选择操作
ExistingFileNewer2=现有文件比安装程序将要安装的文件更新。
ExistingFileNewerOverwriteExisting=覆盖现有文件(&O)
ExistingFileNewerKeepExisting=保留现有文件（推荐）(&K)
ExistingFileNewerOverwriteOrKeepAll=对接下来的文件冲突执行相同操作(&D)
ErrorChangingAttr=更改文件属性时出错：
ErrorCreatingTemp=无法在目标文件夹中创建临时文件：
ErrorReadingSource=读取源文件时出错：
ErrorCopying=复制文件时出错：
ErrorDownloading=下载文件时出错：
ErrorExtracting=解压文件时出错：
ErrorReplacingExistingFile=替换现有文件时出错：
ErrorRestartReplace=无法安排重启后替换文件：
ErrorRenamingTemp=无法重命名目标文件夹中的文件：
ErrorRegisterServer=无法注册 DLL 或 OCX：
ErrorRegSvr32Failed=RegSvr32 执行失败，退出代码 %1
ErrorRegisterTypeLib=无法注册类型库：%1

UninstallDisplayNameMark=%1（%2）
UninstallDisplayNameMarks=%1（%2，%3）
UninstallDisplayNameMark32Bit=32 位
UninstallDisplayNameMark64Bit=64 位
UninstallDisplayNameMarkAllUsers=所有用户
UninstallDisplayNameMarkCurrentUser=当前用户
ErrorOpeningReadme=无法打开自述文件。
ErrorRestartingComputer=安装程序无法重启电脑。请手动重启。

UninstallNotFound=文件“%1”不存在，无法卸载。
UninstallOpenError=无法打开“%1”，无法卸载
UninstallUnsupportedVer=此版本的卸载程序无法识别卸载日志“%1”的格式，无法卸载
UninstallUnknownEntry=卸载日志中有无法识别的条目（%1）
ConfirmUninstall=确定要卸载 %1 及其所有组件吗？
UninstallOnlyOnWin64=只能在 64 位 Windows 上卸载此程序。
OnlyAdminCanUninstall=卸载此程序需要管理员权限。
UninstallStatusLabel=正在卸载 %1，请稍候。
UninstalledAll=%1 已成功卸载。
UninstalledMost=%1 卸载完成。%n%n部分项目无法移除，可以手动删除。
UninstalledAndNeedsRestart=卸载 %1 需要重启电脑。%n%n是否立即重启？
UninstallDataCorrupted=文件“%1”已损坏，无法卸载
ConfirmDeleteSharedFileTitle=删除共享文件
ConfirmDeleteSharedFile2=系统报告以下共享文件已无程序使用。是否删除该文件？%n%n如果其他程序仍在使用此文件，删除后可能无法正常运行。若不确定，请选择“否”。
SharedFileNameLabel=文件名：
SharedFileLocationLabel=位置：
WizardUninstalling=卸载进度
StatusUninstalling=正在卸载 %1…
ShutdownBlockReasonInstallingApp=正在安装 %1。
ShutdownBlockReasonUninstallingApp=正在卸载 %1。

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："

[Files]
Source: "..\build\stage\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"
Name: "{group}\卸载 {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "立即运行 {#MyAppName}"; Flags: nowait postinstall skipifsilent
