# -*- coding: utf-8 -*-
"""清月 · 本地语音识别服务

用 WhisperX 便携包里的 faster-whisper：模型只加载一次，之后每次识别都很快。
由「启动语音识别.bat」拉起，默认监听 127.0.0.1:9881；清月后端 /ai/voice/asr 把录音转发过来。

接口：
  GET  /health   服务状态（模型、设备、语言）
  POST /asr      上传音频（表单字段 file，可带 language=zh/auto），返回 {"text": "..."}
"""

import os
import tempfile
import time
from pathlib import Path

from fastapi import FastAPI, File, Query, UploadFile
from fastapi.responses import JSONResponse


def env_path(name, default):
    value = os.environ.get(name)
    return Path(value) if value else default


ROOT = env_path("WHISPERX_ROOT", Path(r"E:\whisperX"))
MODEL_DIR = env_path("WHISPER_MODEL", ROOT / "pretrained_models" / "Systran-faster-whisper-large-v3")
PORT = int(os.environ.get("ASR_PORT", "9881"))
HOST = os.environ.get("ASR_HOST", "127.0.0.1")

state = {
    "model": None,
    "device": os.environ.get("WHISPER_DEVICE", "cuda"),
    "compute": os.environ.get("WHISPER_COMPUTE", "float16"),
    "error": "",
}

app = FastAPI(title="Qingyue ASR")


def load_model():
    """加载模型；显卡跑不起来就退回 CPU，慢一点但能用。"""
    if state["model"] is not None:
        return
    from faster_whisper import WhisperModel

    attempts = [(state["device"], state["compute"])]
    if state["device"] != "cpu":
        attempts.append(("cpu", "int8"))

    last = None
    for device, compute in attempts:
        try:
            print(f"[asr] 正在加载模型 {MODEL_DIR}（{device}/{compute}）…", flush=True)
            model = WhisperModel(str(MODEL_DIR), device=device, compute_type=compute, local_files_only=True)
            state["model"] = model
            state["device"] = device
            state["compute"] = compute
            state["error"] = ""
            print(f"[asr] 模型加载完成（{device}/{compute}）", flush=True)
            return
        except Exception as exc:  # noqa: BLE001 - 换下一个后端再试
            last = exc
            print(f"[asr] {device}/{compute} 加载失败：{exc}", flush=True)
    state["error"] = str(last)
    raise last


def warmup():
    """先空跑一小段静音：第一次识别要初始化 CUDA / 特征提取，预热后点麦克风就不用等十几秒。"""
    import array
    import wave

    rate = 16000
    silence = array.array("h", (0 for _ in range(rate)))
    handle = tempfile.NamedTemporaryFile(delete=False, suffix=".wav")
    try:
        with wave.open(handle, "wb") as wav:
            wav.setnchannels(1)
            wav.setsampwidth(2)
            wav.setframerate(rate)
            wav.writeframes(silence.tobytes())
        handle.close()
        started = time.time()
        # 关掉 VAD，让解码器真的跑一遍，第一次点麦克风才不会等十几秒
        segments, _ = state["model"].transcribe(
            handle.name, language="zh", vad_filter=False, beam_size=1
        )
        list(segments)
        print(f"[asr] 预热完成（{time.time() - started:.1f}s）", flush=True)
    except Exception as exc:  # noqa: BLE001 - 预热失败不影响正式识别
        print(f"[asr] 预热失败：{exc}", flush=True)
    finally:
        try:
            os.unlink(handle.name)
        except OSError:
            pass


@app.get("/health")
def health():
    return {
        "ready": state["model"] is not None,
        "model": str(MODEL_DIR),
        "device": state["device"],
        "compute": state["compute"],
        "error": state["error"],
    }


@app.post("/asr")
async def asr(file: UploadFile = File(...), language: str = Query("zh")):
    try:
        load_model()
    except Exception as exc:  # noqa: BLE001
        return JSONResponse(status_code=503, content={"message": f"语音识别模型没加载成功：{exc}"})

    data = await file.read()
    if not data:
        return JSONResponse(status_code=400, content={"message": "录音是空的"})

    suffix = Path(file.filename or "voice.wav").suffix or ".wav"
    handle = tempfile.NamedTemporaryFile(delete=False, suffix=suffix)
    try:
        handle.write(data)
        handle.close()
        lang = None if language in ("", "auto") else language
        started = time.time()
        segments, info = state["model"].transcribe(
            handle.name,
            language=lang,
            beam_size=5,
            vad_filter=True,
            condition_on_previous_text=False,
        )
        text = "".join(segment.text for segment in segments).strip()
        return {
            "text": text,
            "language": info.language,
            "language_probability": round(float(info.language_probability), 3),
            "ms": int((time.time() - started) * 1000),
        }
    except Exception as exc:  # noqa: BLE001
        return JSONResponse(status_code=500, content={"message": f"识别失败：{exc}"})
    finally:
        try:
            os.unlink(handle.name)
        except OSError:
            pass


if __name__ == "__main__":
    import uvicorn

    print(f"[asr] 识别服务：http://{HOST}:{PORT}  模型：{MODEL_DIR}", flush=True)
    try:
        load_model()
        warmup()
    except Exception as exc:  # noqa: BLE001
        print(f"[asr] 预加载失败，第一次识别时再试：{exc}", flush=True)
    uvicorn.run(app, host=HOST, port=PORT, log_level="warning")
