@echo off
setlocal
chcp 936 >nul

rem GPT-SoVITS 安装目录，可用参数指定：启动语音合成.bat "E:\GPT-SoVITS-v5-20261006"
set "GPT_SOVITS_ROOT=E:\GPT-SoVITS-v5-20261006"
if not "%~1"=="" set "GPT_SOVITS_ROOT=%~1"

set "PORT=9880"
set "PROJECT=%~dp0"
set "QUIET=%PROJECT%voice\api_v2_quiet.py"

if not exist "%GPT_SOVITS_ROOT%\runtime\python.exe" (
    echo [错误] 没找到 GPT-SoVITS 的运行环境：%GPT_SOVITS_ROOT%\runtime\python.exe
    pause
    exit /b 1
)
if not exist "%GPT_SOVITS_ROOT%\api_v2.py" (
    echo [错误] 没找到 %GPT_SOVITS_ROOT%\api_v2.py
    pause
    exit /b 1
)
if not exist "%QUIET%" (
    echo [错误] 没找到日志过滤脚本：%QUIET%
    echo        请确认 qingyue-pet\voice\api_v2_quiet.py 还在
    pause
    exit /b 1
)

rem 端口已经有人占着就直接提示，不再起第二个
netstat -ano | findstr /r /c:":%PORT% .*LISTENING" >nul
if not errorlevel 1 (
    echo 语音合成已经在运行：http://127.0.0.1:%PORT%
    echo 不用重复启动，关掉这个窗口就行。
    pause
    exit /b 0
)

title 清月 · 语音合成（GPT-SoVITS）
cd /d "%GPT_SOVITS_ROOT%"

rem 统一走 api_v2_quiet.py：推理过程的刷屏日志会被过滤，只留启动信息和报错
"%GPT_SOVITS_ROOT%\runtime\python.exe" "%QUIET%" -a 127.0.0.1 -p %PORT% -c GPT_SoVITS/configs/tts_infer.yaml

echo.
echo 语音合成服务已退出。
pause
