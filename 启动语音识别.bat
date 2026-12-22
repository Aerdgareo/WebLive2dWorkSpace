@echo off
setlocal
cd /d "%~dp0"
title 清月 · 语音识别（WhisperX）
chcp 936 >nul

rem WhisperX 便携包目录，可用参数指定：启动语音识别.bat "D:\whisperX"
set "WHISPERX_ROOT=E:\whisperX"
if not "%~1"=="" set "WHISPERX_ROOT=%~1"

set "PORT=9881"
set "PYTHON_EXE=%WHISPERX_ROOT%\python_embeded\python.exe"
set "ASR_SCRIPT=%~dp0voice\asr_server.py"

if not exist "%PYTHON_EXE%" (
    echo [错误] 没找到 WhisperX 的 Python：%PYTHON_EXE%
    echo 请把 启动语音识别.bat 里的 WHISPERX_ROOT 改成 WhisperX 实际目录，
    echo 或者用参数启动：启动语音识别.bat "D:\whisperX"
    pause
    exit /b 1
)
if not exist "%ASR_SCRIPT%" (
    echo [错误] 没找到 %ASR_SCRIPT%
    pause
    exit /b 1
)

rem 已经开着就直接提示
netstat -ano | findstr /r /c:":%PORT% .*LISTENING" >nul
if not errorlevel 1 (
    echo 语音识别已经在运行：http://127.0.0.1:%PORT%
    timeout /t 3 >nul
    exit /b 0
)

rem 便携包里的 CUDA 运行库要放在 PATH 最前面，显卡才能用上
set "PATH=%WHISPERX_ROOT%\cuda;%PATH%"
set "TRANSFORMERS_OFFLINE=1"
set "HF_HUB_OFFLINE=1"
set "WHISPERX_ROOT=%WHISPERX_ROOT%"
set "ASR_PORT=%PORT%"

echo ========================================
echo   清月 · 语音识别服务
echo   地址：http://127.0.0.1:%PORT%
echo   模型只加载一次，关掉这个窗口就停止服务
echo ========================================
echo.

"%PYTHON_EXE%" "%ASR_SCRIPT%"
pause
