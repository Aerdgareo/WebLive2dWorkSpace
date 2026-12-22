# -*- coding: utf-8 -*-
"""清月的语音合成启动器：在 GPT-SoVITS 的 api_v2.py 外面包一层，把刷屏日志滤掉。

直接跑 api_v2.py 时终端会刷这些东西：
    semantic_tokens shape:torch.Size([1, 22])
    seg_idx: 5
    ########## 提取文本Bert特征 ##########
    100%|████| 1/1 [00:00<00:00, 653.22it/s]
这些是推理过程的调试输出，对使用者没有意义。这里只保留启动信息、警告和报错。

用法（工作目录必须是 GPT-SoVITS 根目录，参数和 api_v2.py 完全一样）：
    runtime\\python.exe <本文件> -a 127.0.0.1 -p 9880 -c GPT_SoVITS/configs/tts_infer.yaml
也可以用 GPT_SOVITS_ROOT 环境变量指定安装目录。
"""

import os
import re
import runpy
import sys


def find_root() -> str:
    """优先用环境变量，其次用本文件相对位置猜，最后回退到本机默认目录。"""
    env = os.environ.get("GPT_SOVITS_ROOT", "").strip()
    if env and os.path.isdir(env):
        return env
    candidates = [
        os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "GPT-SoVITS-v5-20261006")),
        r"E:\GPT-SoVITS-v5-20261006",
    ]
    for path in candidates:
        if os.path.isfile(os.path.join(path, "api_v2.py")):
            return path
    return candidates[-1]


def read_model_info(root: str) -> dict:
    """从 tts_infer.yaml 的 custom 段读当前权重，纯粹为了启动横幅好看一点。"""
    info = {"version": "", "gpt": "", "sovits": ""}
    path = os.path.join(root, "GPT_SoVITS", "configs", "tts_infer.yaml")
    try:
        with open(path, "r", encoding="utf-8") as handle:
            in_custom = False
            for raw in handle:
                line = raw.rstrip("\n")
                if line and not line.startswith(" "):
                    in_custom = line.strip() == "custom:"
                    continue
                if not in_custom or ":" not in line:
                    continue
                key, value = line.strip().split(":", 1)
                value = value.strip()
                if key == "version":
                    info["version"] = value
                elif key == "t2s_weights_path":
                    info["gpt"] = value
                elif key == "vits_weights_path":
                    info["sovits"] = value
    except OSError:
        pass
    return info


# 推理过程的调试输出，整行丢掉
NOISE = re.compile(
    r"semantic_tokens shape|seg_idx:|it/s\]|it\]|^\s*\d+%\|"
    r"|^#{3,}|提取文本|前端处理后的文本|INFO:.*waiting for application startup",
    re.IGNORECASE,
)


class QuietStream:
    """按行过滤 stdout/stderr；tqdm 的进度条用 \\r 刷新，这里直接压成一行处理。"""

    def __init__(self, out):
        self.out = out
        self.buf = ""

    def write(self, text):
        if not isinstance(text, str):
            text = str(text)
        self.buf += text.replace("\r", "\n")
        while "\n" in self.buf:
            line, self.buf = self.buf.split("\n", 1)
            self.emit(line)
        return len(text)

    def emit(self, line):
        body = line.rstrip()
        if not body.strip():
            return
        if NOISE.search(body):
            return
        self.out.write(body + "\n")
        self.out.flush()

    def flush(self):
        if self.buf.strip():
            self.emit(self.buf)
            self.buf = ""
        self.out.flush()

    def isatty(self):
        return False


def banner(root: str) -> None:
    info = read_model_info(root)
    print("=" * 52)
    print("  清月 · 语音合成服务（GPT-SoVITS）")
    if info["version"]:
        print(f"  版本：{info['version']}")
    if info["gpt"]:
        print(f"  GPT 权重：{info['gpt']}")
    if info["sovits"]:
        print(f"  SoVITS 权重：{info['sovits']}")
    print("  地址：http://127.0.0.1:9880")
    print("  模型加载中，首次大约 20–60 秒；加载完会打印 Uvicorn running")
    print("  关闭本窗口即停止服务")
    print("=" * 52)


def main() -> int:
    root = find_root()
    entry = os.path.join(root, "api_v2.py")
    if not os.path.isfile(entry):
        print(f"[错误] 没找到 {entry}")
        print("       请设置环境变量 GPT_SOVITS_ROOT 指向 GPT-SoVITS 安装目录")
        return 1

    # 这些环境变量能少掉一大半第三方库的进度条和警告
    os.environ.setdefault("TQDM_DISABLE", "1")
    os.environ.setdefault("TRANSFORMERS_VERBOSITY", "error")
    os.environ.setdefault("HF_HUB_DISABLE_PROGRESS_BARS", "1")
    os.environ.setdefault("PYTHONWARNINGS", "ignore")

    os.chdir(root)
    sys.path.insert(0, root)

    banner(root)
    real_out, real_err = sys.stdout, sys.stderr
    sys.stdout = QuietStream(real_out)
    sys.stderr = QuietStream(real_err)
    try:
        runpy.run_path(entry, run_name="__main__")
    except SystemExit as exc:
        return int(exc.code or 0)
    except KeyboardInterrupt:
        print("\n已停止语音合成服务")
    except Exception as exc:  # 起不来时至少让人看懂原因
        print(f"[错误] 语音合成服务启动失败：{exc}")
        import traceback

        traceback.print_exc(file=real_err)
        return 1
    finally:
        sys.stdout, sys.stderr = real_out, real_err
        print("\n语音合成服务已退出")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
