@echo off
chcp 65001 >nul
setlocal
set "LEAFDROP_PYTHON=%~dp0.venv\Scripts\python.exe"
if not exist "%LEAFDROP_PYTHON%" (
    echo 未找到 LeafDrop AI 的虚拟环境：%LEAFDROP_PYTHON%
    echo 请按 README.md 中的安装步骤创建 .venv 并安装依赖。
    exit /b 1
)
"%LEAFDROP_PYTHON%" "%~dp0desktop_app.py" %*
exit /b %errorlevel%
