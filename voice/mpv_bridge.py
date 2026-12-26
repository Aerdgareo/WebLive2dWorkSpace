"""清月一起看：本机 mpv 桥接服务（仅标准库）。

网页通过 http://127.0.0.1:8091 调用本机 mpv 播放视频，
并定时把当前画面截图成 jpg 供网页查询进度 / 暂停 / 跳转。
"""

import base64
import ctypes
from collections import deque
import glob
import json
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST = '127.0.0.1'
PORT = 8091

STATE_DIR = os.path.join(tempfile.gettempdir(), 'qingyue-mpv')
FRAME_PATH = os.path.join(STATE_DIR, 'frame.jpg')
STATUS_PATH = os.path.join(STATE_DIR, 'status.json')
CMD_PATH = os.path.join(STATE_DIR, 'cmd.txt')
# 网页里拖进来的文件：浏览器拿不到本机路径，先由桥接流式落到临时目录再交给播放器
DROP_DIR = os.path.join(STATE_DIR, 'drop')
LUA_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'qingyue_mpv.lua')

# 网页里 <video> 直接播本地文件用；扩展名认不出来的一律按二进制流发
MEDIA_TYPES = {
    '.mp4': 'video/mp4', '.m4v': 'video/mp4', '.webm': 'video/webm',
    '.mkv': 'video/x-matroska', '.mov': 'video/quicktime', '.avi': 'video/x-msvideo',
    '.flv': 'video/x-flv', '.ts': 'video/mp2t',
    '.mp3': 'audio/mpeg', '.m4a': 'audio/mp4', '.wav': 'audio/wav',
    '.flac': 'audio/flac', '.ogg': 'audio/ogg',
    '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.png': 'image/png',
    '.gif': 'image/gif', '.webp': 'image/webp',
}

_mpv_proc = None
_lock = threading.Lock()

# 网页「浏览」里只列这些视频格式，图片 / 音频不混进来
VIDEO_TYPES = {
    '.mp4', '.m4v', '.webm', '.mkv', '.mov', '.avi', '.flv',
    '.ts', '.wmv', '.mpg', '.mpeg', '.3gp', '.rmvb', '.rm',
}

# 外挂字幕：/subtitle 转成 WebVTT（旧链路），/subtitles 直接返回样式表 + 台词给页面自己画
SUB_TYPES = ('.vtt', '.srt', '.ass', '.ssa')

# 字幕字体：网页用 FontFace 加载本机字体文件（ASS 里指定的字体没装也能按原样画）
FONT_TYPES = ('.ttf', '.otf', '.woff', '.woff2')
FONT_MEDIA_TYPES = {'.ttf': 'font/ttf', '.otf': 'font/otf', '.woff': 'font/woff', '.woff2': 'font/woff2'}
FONT_SUBDIRS = ('fonts', 'sub', 'subtitles')


def find_mpv():
    """按约定顺序查找 mpv 可执行文件。"""
    fixed = r'D:\mpv\mpv-lazy\mpv.exe'
    if os.path.isfile(fixed):
        return fixed
    for d in os.environ.get('PATH', '').split(os.pathsep):
        d = d.strip().strip('"')
        if not d:
            continue
        cand = os.path.join(d, 'mpv.exe')
        if os.path.isfile(cand):
            return cand
    for cand in (r'C:\Program Files\mpv\mpv.exe',):
        if os.path.isfile(cand):
            return cand
    return None


# ---------- 屏幕截图：给「切图问答」用 ----------
SCREEN_PATH = os.path.join(STATE_DIR, 'screen.jpg')

CAPTURE_SCRIPT = """
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$b = [System.Windows.Forms.SystemInformation]::VirtualScreen
$bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen($b.Left, $b.Top, 0, 0, $bmp.Size)
$bmp.Save('{path}', [System.Drawing.Imaging.ImageFormat]::Jpeg)
$g.Dispose()
$bmp.Dispose()
"""


def _run_powershell(script):
    """用 -EncodedCommand 跑一段 PowerShell，省得纠结引号转义。"""
    encoded = base64.b64encode(script.encode('utf-16-le')).decode('ascii')
    return subprocess.run(
        ['powershell', '-NoProfile', '-NonInteractive', '-EncodedCommand', encoded],
        capture_output=True, timeout=30,
        creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0),
    )


def _find_window(title_part):
    """按标题模糊找窗口（用来最小化看板娘所在的浏览器）。找不到返回 0。"""
    if not title_part:
        return 0
    user32 = ctypes.windll.user32
    hits = []

    @ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)
    def _enum(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        if title_part.lower() in buf.value.lower():
            hits.append(hwnd)
            return False
        return True

    user32.EnumWindows(_enum, 0)
    return hits[0] if hits else 0


def capture_screen(mode='browser', title=''):
    """截一张整屏 jpg，返回 (数据, 错误)。

    mode=browser：直接截，看板娘所在的浏览器就在画面里；
    mode=desktop：先把标题匹配到的窗口最小化，截完再还原，等于「排除当前浏览器」。
    """
    os.makedirs(STATE_DIR, exist_ok=True)
    try:
        os.remove(SCREEN_PATH)
    except OSError:
        pass

    user32 = ctypes.windll.user32
    hwnd = _find_window(title) if mode == 'desktop' else 0
    minimized = False
    if hwnd:
        user32.ShowWindow(hwnd, 6)  # SW_MINIMIZE
        minimized = True
        time.sleep(0.7)
    try:
        proc = _run_powershell(CAPTURE_SCRIPT.format(path=SCREEN_PATH))
    finally:
        if minimized:
            user32.ShowWindow(hwnd, 9)  # SW_RESTORE
            user32.SetForegroundWindow(hwnd)

    if not os.path.isfile(SCREEN_PATH) or os.path.getsize(SCREEN_PATH) == 0:
        err = (proc.stderr or b'').decode('utf-8', 'ignore').strip()
        return None, err or '截屏失败'

    with open(SCREEN_PATH, 'rb') as f:
        return f.read(), None


def find_ffmpeg():
    """找 ffmpeg：先看约定位置，再看 winget 装的目录，最后扫 PATH。
    找不到就返回 None（页面会提示装 ffmpeg）。"""
    local = os.environ.get('LOCALAPPDATA', '')
    fixed = [
        r'D:\mpv\mpv-lazy\ffmpeg.exe',
        r'D:\mpv\ffmpeg.exe',
        r'C:\ffmpeg\bin\ffmpeg.exe',
        r'C:\ffmpeg\ffmpeg.exe',
        r'C:\Program Files\ffmpeg\bin\ffmpeg.exe',
        r'C:\Program Files\WinGet\Links\ffmpeg.exe',
    ]
    # winget 机器级安装：实体在 Program Files\WinGet\Packages\Gyan.FFmpeg_*
    for hit in glob.glob(r'C:\Program Files\WinGet\Packages\Gyan.FFmpeg*\**\bin\ffmpeg.exe', recursive=True):
        fixed.append(hit)
    if local:
        # winget 用户级安装：快捷方式在 WinGet\Links，实体在 Packages\Gyan.FFmpeg_*
        fixed.append(os.path.join(local, 'Microsoft', 'WinGet', 'Links', 'ffmpeg.exe'))
        for hit in glob.glob(os.path.join(local, 'Microsoft', 'WinGet', 'Packages',
                                          'Gyan.FFmpeg*', '**', 'bin', 'ffmpeg.exe'), recursive=True):
            fixed.append(hit)
    for cand in fixed:
        if os.path.isfile(cand):
            return cand
    for d in os.environ.get('PATH', '').split(os.pathsep):
        d = d.strip().strip('"')
        if not d:
            continue
        cand = os.path.join(d, 'ffmpeg.exe')
        if os.path.isfile(cand):
            return cand
    return None


def _remove(path):
    try:
        if os.path.isfile(path):
            os.remove(path)
    except OSError:
        pass


def clear_state():
    for p in (FRAME_PATH, STATUS_PATH, CMD_PATH):
        _remove(p)


def clean_drop(keep_dir=''):
    """清理拖入文件的临时副本；keep_dir 是当前正在用的那一次的目录，保留。"""
    try:
        names = os.listdir(DROP_DIR)
    except OSError:
        return
    keep = os.path.normcase(os.path.abspath(keep_dir)) if keep_dir else ''
    for name in names:
        folder = os.path.join(DROP_DIR, name)
        if keep and os.path.normcase(os.path.abspath(folder)) == keep:
            continue
        if os.path.isdir(folder):
            shutil.rmtree(folder, ignore_errors=True)
        else:
            _remove(folder)


def in_drop_dir(path):
    try:
        target = os.path.normcase(os.path.abspath(path))
        base = os.path.normcase(os.path.abspath(DROP_DIR))
        return target == base or target.startswith(base + os.sep)
    except (OSError, ValueError):
        return False


def _read_text(path):
    """字幕文件常见 utf-8 / GBK 两种编码，挨个试。"""
    with open(path, 'rb') as f:
        raw = f.read()
    for enc in ('utf-8-sig', 'utf-8', 'gb18030', 'utf-16'):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode('utf-8', 'ignore')


def _norm_ts(value):
    """把 00:00:01,200 / 0:00:01.20 统一成 WebVTT 的 00:00:01.200。"""
    v = (value or '').strip().replace(',', '.')
    parts = v.split(':')
    if len(parts) == 3:
        h, m, rest = parts
    elif len(parts) == 2:
        h, m, rest = '0', parts[0], parts[1]
    else:
        return v
    sec, _, frac = rest.partition('.')
    frac = (frac + '000')[:3]
    try:
        return '%02d:%02d:%02d.%s' % (int(h), int(m), int(float(sec)), frac)
    except ValueError:
        return v


def _srt_to_vtt(text):
    """srt → vtt：去掉序号行，时间戳逗号改点并补足毫秒。"""
    out = ['WEBVTT', '']
    for line in text.replace('\r\n', '\n').replace('\r', '\n').split('\n'):
        s = line.strip()
        if '-->' in s:
            left, _, right = s.partition('-->')
            right = right.split()[0] if right.split() else ''
            out.append('%s --> %s' % (_norm_ts(left), _norm_ts(right)))
        elif s.isdigit():
            continue
        else:
            out.append(line)
    return '\n'.join(out)


def _ass_to_vtt(text):
    """ass/ssa → vtt：只保留 Dialogue 行的时间和对白，去掉样式标签。"""
    out = ['WEBVTT', '']
    for line in text.replace('\r\n', '\n').split('\n'):
        if not line.lower().startswith('dialogue:'):
            continue
        parts = line.split(':', 1)[1].split(',', 9)
        if len(parts) < 10:
            continue
        start, end, body = parts[1], parts[2], parts[9]
        body = re.sub(r'\{[^}]*\}', '', body).replace('\\N', '\n').replace('\\n', '\n')
        if not body.strip():
            continue
        out.append('%s --> %s' % (_norm_ts(start), _norm_ts(end)))
        out.append(body.strip())
        out.append('')
    return '\n'.join(out)


# ==================== 带样式的字幕（页面自己渲染，按字幕文件里的 ASS 样式） ====================

def _ts_seconds(value):
    """字幕时间戳 → 秒：H:MM:SS.cc、0:00:01.20、00:00:01,200 都认。"""
    v = (value or '').strip().replace(',', '.')
    parts = v.split(':')
    try:
        if len(parts) == 3:
            return int(parts[0]) * 3600 + int(parts[1]) * 60 + float(parts[2])
        if len(parts) == 2:
            return int(parts[0]) * 60 + float(parts[1])
        return float(v)
    except ValueError:
        return 0.0


def _int_or(value, default=0):
    try:
        return int(float(str(value).strip()))
    except (TypeError, ValueError):
        return default


def _float_or(value, default=0.0):
    try:
        return float(str(value).strip())
    except (TypeError, ValueError):
        return default


def _ass_color(value, default='#ffffff'):
    """ASS 颜色 &HAABBGGRR / &HBBGGRR& → CSS rgba；alpha 越大越透明。"""
    v = (value or '').strip().upper()
    if not v.startswith('&H'):
        return default
    v = v[2:].rstrip('&')
    if len(v) > 8:
        v = v[-8:]
    if len(v) < 8:
        v = '00' + v.rjust(6, '0')
    if len(v) != 8:
        return default
    try:
        alpha = int(v[0:2], 16)
        b = int(v[2:4], 16)
        g = int(v[4:6], 16)
        r = int(v[6:8], 16)
    except ValueError:
        return default
    return 'rgba(%d, %d, %d, %s)' % (r, g, b, round((255 - alpha) / 255, 3))


def _ass_styles(text):
    """解析 [Script Info] 的 PlayRes 和 [V4+ Styles] / [V4 Styles] 的样式表。"""
    play_x, play_y = 0, 0
    styles = {}
    section = ''
    fmt = []
    for raw in text.replace('\r\n', '\n').replace('\r', '\n').split('\n'):
        line = raw.strip()
        if not line:
            continue
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1].strip().lower()
            fmt = []
            continue
        key, _, val = line.partition(':')
        key = key.strip().lower()
        if section == 'script info':
            if key == 'playresx':
                play_x = _int_or(val, 0)
            elif key == 'playresy':
                play_y = _int_or(val, 0)
            continue
        if section not in ('v4+ styles', 'v4 styles'):
            continue
        if key == 'format':
            fmt = [p.strip().lower() for p in val.split(',')]
            continue
        if key != 'style' or not fmt:
            continue
        row = dict(zip(fmt, [p.strip() for p in val.split(',')]))
        name = row.get('name', '')
        if not name:
            continue
        styles[name] = {
            'font': row.get('fontname') or 'Microsoft YaHei',
            'size': max(1.0, _float_or(row.get('fontsize'), 24)),
            'color': _ass_color(row.get('primarycolour'), '#ffffff'),
            'outlineColor': _ass_color(row.get('outlinecolour'), 'rgba(0, 0, 0, 0.9)'),
            'backColor': _ass_color(row.get('backcolour'), 'rgba(0, 0, 0, 0.55)'),
            'bold': _int_or(row.get('bold'), 0) != 0,
            'italic': _int_or(row.get('italic'), 0) != 0,
            'underline': _int_or(row.get('underline'), 0) != 0,
            'strike': _int_or(row.get('strikeout'), 0) != 0,
            'borderStyle': _int_or(row.get('borderstyle'), 1),
            'outline': max(0.0, _float_or(row.get('outline'), 0)),
            'shadow': max(0.0, _float_or(row.get('shadow'), 0)),
            'alignment': _int_or(row.get('alignment'), 2),
            'marginL': _int_or(row.get('marginl'), 10),
            'marginR': _int_or(row.get('marginr'), 10),
            'marginV': _int_or(row.get('marginv'), 10),
        }
    return {'x': play_x, 'y': play_y}, styles


def _ass_cues(text):
    """解析 [Events] 的 Dialogue：台词 + 用到的样式名 + 单独的行内边距。"""
    cues = []
    section = ''
    fmt = []
    for raw in text.replace('\r\n', '\n').replace('\r', '\n').split('\n'):
        line = raw.strip()
        if not line:
            continue
        if line.startswith('[') and line.endswith(']'):
            section = line[1:-1].strip().lower()
            fmt = []
            continue
        if section != 'events':
            continue
        key, _, val = line.partition(':')
        key = key.strip().lower()
        if key == 'format':
            fmt = [p.strip().lower() for p in val.split(',')]
            continue
        if key != 'dialogue':
            continue
        if fmt:
            row = dict(zip(fmt, val.split(',', len(fmt) - 1)))
        else:
            cols = val.split(',', 9)
            if len(cols) < 10:
                continue
            row = {'layer': cols[0], 'start': cols[1], 'end': cols[2], 'style': cols[3],
                   'name': cols[4], 'marginl': cols[5], 'marginr': cols[6],
                   'marginv': cols[7], 'effect': cols[8], 'text': cols[9]}
        # 行内标签（{\i1} \pos(...) 这些）留着，页面按它们覆盖样式；这里只处理换行和空格
        body = (row.get('text') or '').replace('\\N', '\n').replace('\\n', '\n').replace('\\h', ' ').strip()
        if not body:
            continue
        cues.append({
            'start': round(_ts_seconds(row.get('start')), 3),
            'end': round(_ts_seconds(row.get('end')), 3),
            'style': (row.get('style') or 'Default').strip(),
            'marginL': _int_or(row.get('marginl'), 0),
            'marginR': _int_or(row.get('marginr'), 0),
            'marginV': _int_or(row.get('marginv'), 0),
            'text': body,
        })
    cues.sort(key=lambda c: c['start'])
    return cues


def _plain_cues(text):
    """srt / vtt → 纯时间轴台词（文件里没样式，页面用默认样式）。"""
    cues = []
    block = []

    def flush():
        if not block:
            return
        idx = next((i for i, line in enumerate(block) if '-->' in line), -1)
        if idx >= 0:
            left, _, right = block[idx].partition('-->')
            right = (right.strip().split() or [''])[0]
            body = '\n'.join(re.sub(r'<[^>]+>', '', line) for line in block[idx + 1:]).strip()
            if body:
                cues.append({
                    'start': round(_ts_seconds(left), 3),
                    'end': round(_ts_seconds(right), 3),
                    'style': 'Default',
                    'marginL': 0, 'marginR': 0, 'marginV': 0,
                    'text': body,
                })
        block.clear()

    for raw in text.replace('\r\n', '\n').replace('\r', '\n').split('\n'):
        if raw.strip():
            block.append(raw.rstrip())
        else:
            flush()
    flush()
    cues.sort(key=lambda c: c['start'])
    return cues


def list_subtitles(video):
    """同目录里跟这条片子相关的字幕：同名的排前面，其次同前缀（EP01.zh.ass / EP01.ja.ass 这种）。"""
    if not video:
        return []
    folder = os.path.dirname(video) or '.'
    stem = os.path.splitext(os.path.basename(video))[0].lower()
    if not stem:
        return []
    exact, related = [], []
    try:
        with os.scandir(folder) as it:
            for entry in it:
                if not entry.is_file():
                    continue
                name, ext = os.path.splitext(entry.name)
                if ext.lower() not in SUB_TYPES:
                    continue
                low = name.lower()
                if low == stem:
                    exact.append(entry.path)
                elif low.startswith(stem):
                    related.append(entry.path)
    except OSError:
        return []
    old = set(os.path.normcase(p) for p in exact + related)
    exact.sort()
    related.sort()
    # 拖入的临时副本目录：里面的字幕都是用户跟视频一起拖进来的，名字不同也算相关
    if in_drop_dir(folder):
        try:
            with os.scandir(folder) as it:
                for entry in it:
                    if not entry.is_file():
                        continue
                    if os.path.splitext(entry.name)[1].lower() not in SUB_TYPES:
                        continue
                    if os.path.normcase(entry.path) not in old:
                        related.append(entry.path)
        except OSError:
            pass
    return exact + related


def list_fonts(video):
    """视频附近可加载的字幕字体：先看 fonts / sub / subtitles 子目录（随视频附带，自动加载），
    再看视频同目录；返回 [{path, name, rel, auto}]。"""
    if not video:
        return []
    folder = os.path.dirname(video) or '.'
    if not os.path.isdir(folder):
        return []
    out, seen = [], set()

    def scan(target, rel_prefix, auto):
        try:
            with os.scandir(target) as it:
                names = sorted((e.name for e in it if e.is_file()
                                and os.path.splitext(e.name)[1].lower() in FONT_TYPES), key=str.lower)
        except OSError:
            return
        for name in names:
            full = os.path.join(target, name)
            key = os.path.normcase(os.path.abspath(full))
            if key in seen:
                continue
            seen.add(key)
            out.append({'path': full, 'name': name, 'rel': rel_prefix + name, 'auto': auto})

    for sub in FONT_SUBDIRS:
        target = os.path.join(folder, sub)
        if os.path.isdir(target):
            scan(target, sub + '/', True)
    scan(folder, '', False)
    return out


def build_subtitle_payload(target):
    """字幕文件 → 页面可渲染的结构：ASS 带完整样式表，srt/vtt 只有时间轴。"""
    ext = os.path.splitext(target)[1].lower()
    text = _read_text(target)
    if ext in ('.ass', '.ssa'):
        play, styles = _ass_styles(text)
        cues = _ass_cues(text)
        kind = 'ass'
    else:
        play, styles = {'x': 0, 'y': 0}, {}
        cues = _plain_cues(text)
        kind = 'plain'
    return {
        'ok': True,
        'type': kind,
        'file': os.path.basename(target),
        'playResX': play.get('x') or 0,
        'playResY': play.get('y') or 0,
        'styles': styles,
        'cues': cues,
    }


def stop_mpv():
    """终止当前 mpv 进程：terminate，等 1s，未退则 kill。"""
    global _mpv_proc
    with _lock:
        proc = _mpv_proc
        _mpv_proc = None
    if proc is None:
        return
    try:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=1)
            except subprocess.TimeoutExpired:
                proc.kill()
                try:
                    proc.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    pass
    except OSError:
        pass


def is_running():
    with _lock:
        proc = _mpv_proc
    return proc is not None and proc.poll() is None


def append_cmd(line):
    with open(CMD_PATH, 'a', encoding='utf-8', newline='\n') as f:
        f.write(line + '\n')


def clean_path(raw):
    """去掉资源管理器「复制文件地址」带的一层首尾引号（英文/全角/弯引号）与多余空白。"""
    text = str(raw or '').strip()
    lines = [s.strip() for s in text.splitlines() if s.strip()]
    if len(lines) > 1:
        text = lines[0]
    for _ in range(4):
        before = text
        text = text.strip()
        if len(text) >= 2:
            a, b = text[0], text[-1]
            if (a, b) in (('"', '"'), ('＂', '＂'), ('“', '”')):
                text = text[1:-1].strip()
        if text == before:
            break
    return text


# 找原文件时跳过的目录：系统/缓存/依赖，免得白扫
LOCATE_SKIP_DIRS = {
    '$recycle.bin', 'system volume information', 'node_modules', '.git', '.svn',
    'windows', 'program files', 'program files (x86)', 'programdata', 'perflogs',
    'msocache', 'recovery', 'config.msi', 'appdata', 'application data',
}


def locate_original_file(name, size=0, mtime_ms=0, dirs=None, budget=5.0):
    """拖入文件时浏览器不告诉网页真实路径，按 文件名 + 大小 + 修改时间 到最近浏览过的目录、
    用户常用目录（桌面/下载/视频/音乐/文档）里找回原文件地址。
    找到就播原文件（原目录里的字幕、续播记录都对得上），找不到返回空串。

    匹配策略：文件名 + 大小是硬条件（大小是强判据，几乎不会撞车），修改时间只用来「选最优」
    ——同一文件经不同卷/复制后 mtime 常会变，早期把它当硬过滤会导致明明在目录里也找不回，
    只能退回临时副本。现在改成：mtime 极接近的立即返回，否则记下差异最小的候选，扫完再返回它。"""
    want = os.path.basename(str(name or '').replace('\\', '/')).strip().lower()
    if not want:
        return ''
    try:
        want_size = int(size)
    except (TypeError, ValueError):
        want_size = -1
    try:
        want_ms = float(mtime_ms)
    except (TypeError, ValueError):
        want_ms = 0.0
    want_mtime = want_ms / 1000.0 if want_ms > 0 else 0.0

    roots = []
    for item in (dirs or []):
        path = clean_path(item)
        if path and os.path.isdir(path):
            roots.append(os.path.abspath(path))
    if os.name == 'nt':
        home = os.path.expanduser('~')
        for sub in ('Desktop', 'Downloads', 'Videos', 'Music', 'Documents'):
            path = os.path.join(home, sub)
            if os.path.isdir(path):
                roots.append(os.path.abspath(path))
    ordered, seen = [], set()
    for root in roots:
        key = os.path.normcase(root)
        if key in seen:
            continue
        seen.add(key)
        ordered.append(root)

    deadline = time.time() + max(0.3, min(10.0, float(budget)))
    fallback = None          # 大小对上、但 mtime 差得多的候选（最优的那个）
    fallback_delta = None
    for root in ordered:
        if time.time() > deadline:
            break
        # 一层层往下找（先浅后深）：平铺的下载/视频目录能马上命中
        queue = deque([root])
        while queue and time.time() <= deadline:
            folder = queue.popleft()
            try:
                with os.scandir(folder) as it:
                    for entry in it:
                        try:
                            if entry.is_dir(follow_symlinks=False):
                                low = entry.name.lower()
                                if low in LOCATE_SKIP_DIRS or low.startswith('.'):
                                    continue
                                queue.append(entry.path)
                            elif entry.name.lower() == want:
                                st = entry.stat(follow_symlinks=False)
                                if want_size > 0 and st.st_size != want_size:
                                    continue
                                if not want_mtime:
                                    return entry.path
                                delta = abs(st.st_mtime - want_mtime)
                                if delta <= 2.5:
                                    return entry.path
                                if fallback is None or delta < fallback_delta:
                                    fallback = entry.path
                                    fallback_delta = delta
                        except OSError:
                            continue
            except OSError:
                continue
    return fallback or ''


def open_media(path, start=0.0):
    """启动（或重启）mpv 播放 path（可选从 start 秒开始）。返回 (ok, payload)。"""
    global _mpv_proc
    path = clean_path(path)
    if not path:
        return False, {'ok': False, 'error': '缺少 path 参数'}

    is_url = path.lower().startswith('http://') or path.lower().startswith('https://')
    # 文件不存在也照样把 mpv 打开（比如文件刚被移走、或者 mpv 自己能处理的特殊路径），
    # 只把「存在与否」带回给页面做提示
    exists = is_url or os.path.isfile(path)

    mpv = find_mpv()
    if mpv is None:
        return False, {'ok': False, 'error': '未找到 mpv 可执行文件'}

    stop_mpv()
    clear_state()
    # 换了新片子：之前拖入的临时副本（mpv 已经停掉、不再占用）可以删了；留着这次要播的那份
    clean_drop(os.path.dirname(path) if in_drop_dir(path) else '')

    args = [
        '--no-fs',
        '--ontop',
        '--keep-open=yes',
        '--force-window=yes',
        '--idle=yes',
        '--osc=yes',
        '--sub-auto=fuzzy',
        '--sub-file-paths=.:sub:subs:subtitles',
        '--title=清月一起看',
        '--screenshot-format=jpg',
        '--screenshot-jpeg-quality=72',
        '--script=' + LUA_PATH,
        '--script-opts=qingyue_out=' + STATE_DIR,
    ]
    # 页面播到一半切 mpv：从同一个位置接着放
    if start and start > 0:
        args.append('--start=%.2f' % start)
    try:
        proc = subprocess.Popen(
            [mpv, path] + args,
            cwd=STATE_DIR,
            shell=False,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except OSError as exc:
        return False, {'ok': False, 'error': '启动 mpv 失败: %s' % exc}

    with _lock:
        _mpv_proc = proc

    if is_url:
        name = urllib.parse.urlparse(path).path
        name = name.rsplit('/', 1)[-1] or path
    else:
        name = os.path.basename(path)
    payload = {'ok': True, 'file': name, 'mpv': mpv, 'exists': exists}
    if not exists:
        payload['missing'] = True
    return True, payload


def read_status():
    """mpv 脚本写出的状态 + 是否还在跑（桥接重启后进程句柄会丢，用状态文件新鲜度兜底）。"""
    payload = {}
    try:
        with open(STATUS_PATH, 'r', encoding='utf-8') as f:
            data = json.load(f)
        if isinstance(data, dict):
            payload = data
    except (OSError, ValueError):
        payload = {}
    running = is_running()
    if not running:
        # lua 脚本每个 tick 都会重写 status.json，2.5 秒内还在写说明 mpv 还活着
        try:
            running = (time.time() - os.path.getmtime(STATUS_PATH)) <= 2.5
        except OSError:
            running = False
    payload['running'] = running
    return payload


# ---------- 磁盘列表：浏览模块切到其它盘 ----------
def _drive_kind(root):
    """盘符类型：removable / fixed / network / cdrom / ram（给前端挑图标）。"""
    try:
        code = ctypes.windll.kernel32.GetDriveTypeW(ctypes.c_wchar_p(root))
    except Exception:
        return 'fixed'
    return {2: 'removable', 3: 'fixed', 4: 'network', 5: 'cdrom', 6: 'ram'}.get(code, 'fixed')


def _drive_label(root):
    """卷标，比如「系统」「数据」；取不到就留空。"""
    try:
        buf = ctypes.create_unicode_buffer(261)
        ok = ctypes.windll.kernel32.GetVolumeInformationW(
            ctypes.c_wchar_p(root), buf, 261, None, None, None, None, 0)
        if ok:
            return buf.value.strip()
    except Exception:
        pass
    return ''


def list_drives():
    """列出本机磁盘（Windows 返回盘符、卷标、类型；其它系统退回根目录）。"""
    if os.name != 'nt':
        return [{'path': '/', 'name': '/', 'label': '', 'kind': 'fixed'}]
    roots = []
    try:
        mask = ctypes.windll.kernel32.GetLogicalDrives()
        for i in range(26):
            if mask & (1 << i):
                roots.append(chr(65 + i) + ':\\')
    except Exception:
        roots = []
    if not roots:
        for letter in 'CDEFGHIJKLMNOPQRSTUVWXYZ':
            root = letter + ':\\'
            if os.path.isdir(root):
                roots.append(root)
    # 系统盘排最前，其余按盘符顺序
    roots.sort(key=lambda r: (0 if r.upper().startswith('C:') else 1, r))
    drives = []
    for root in roots:
        drives.append({
            'path': root,
            'name': root.rstrip('\\'),
            'label': _drive_label(root),
            'kind': _drive_kind(root),
        })
    return drives


class Handler(BaseHTTPRequestHandler):
    server_version = 'QingyueMpv/1.0'
    protocol_version = 'HTTP/1.1'

    def log_message(self, fmt, *args):
        pass

    def _cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Methods', 'GET, POST, OPTIONS')
        self.send_header('Access-Control-Allow-Headers', '*')

    def _send_bytes(self, body, content_type, code=200, no_store=True, cache=None):
        self.send_response(code)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        if cache:
            self.send_header('Cache-Control', cache)
        elif no_store:
            self.send_header('Cache-Control', 'no-store')
        self._cors()
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_json(self, payload, code=200):
        body = json.dumps(payload, ensure_ascii=False).encode('utf-8')
        self._send_bytes(body, 'application/json; charset=utf-8', code)

    def _send_upload(self, name, folder=''):
        """接收网页拖进来的文件：按 Content-Length 流式写进临时目录，保留原文件名/扩展名。
        浏览器出于安全拿不到拖入文件的真实路径，只能这样交给本机播放器。
        folder 是前端一次拖拽共用的批次号：同一次拖入的视频和字幕会落在同一个目录里。"""
        raw = os.path.basename((name or '').replace('\\', '/')).strip()
        safe = re.sub(r'[<>:"/\\|?*\x00-\x1f]', '_', raw).strip('. ') or 'dropped.bin'
        try:
            total = int(self.headers.get('Content-Length') or '0')
        except ValueError:
            total = 0
        if total <= 0:
            self._send_json({'ok': False, 'error': '没有收到文件内容'}, 400)
            return
        token = re.sub(r'[^A-Za-z0-9_-]', '', str(folder or ''))[:40]
        try:
            os.makedirs(DROP_DIR, exist_ok=True)
            if token:
                batch = os.path.join(DROP_DIR, 'b-' + token)
            else:
                batch = os.path.join(DROP_DIR, time.strftime('%Y%m%d-%H%M%S-') + str(int(time.time() * 1000) % 1000).zfill(3))
            os.makedirs(batch, exist_ok=True)
        except OSError as exc:
            self._send_json({'ok': False, 'error': '建临时目录失败: %s' % exc}, 500)
            return
        target = os.path.join(batch, safe)
        remaining = total
        try:
            with open(target, 'wb') as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(1024 * 1024, remaining))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)
        except OSError as exc:
            self._send_json({'ok': False, 'error': '写临时文件失败: %s' % exc}, 500)
            return
        if remaining > 0:
            _remove(target)
            try:
                os.rmdir(batch)
            except OSError:
                pass
            self._send_json({'ok': False, 'error': '文件传输中断'}, 400)
            return
        # 上一次拖入的临时副本可以清掉，只留这次这份（同批次里的其它文件保留）
        clean_drop(batch)
        self._send_json({'ok': True, 'path': target, 'name': safe, 'size': total})

    def _send_events(self):
        """状态推送（SSE）：mpv 的时间/暂停一变就推给页面，不用再 400ms 轮询。"""
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self._cors()
        self.end_headers()
        last = None
        idle = 0
        try:
            while True:
                data = read_status()
                payload = {
                    'time': round(float(data.get('time') or 0), 2),
                    'duration': round(float(data.get('duration') or 0), 2),
                    'paused': bool(data.get('paused')),
                    'file': data.get('file') or '',
                    'running': bool(data.get('running')),
                }
                key = (payload['time'], payload['paused'], payload['file'], payload['running'])
                if key != last:
                    last = key
                    idle = 0
                    line = 'data: ' + json.dumps(payload, ensure_ascii=False) + '\n\n'
                    self.wfile.write(line.encode('utf-8'))
                    self.wfile.flush()
                else:
                    idle += 1
                    # 5 秒没变化发个心跳，免得中间代理/浏览器把连接当死连接掐掉
                    if idle >= 50:
                        idle = 0
                        self.wfile.write(b': ping\n\n')
                        self.wfile.flush()
                time.sleep(0.1)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            self.close_connection = True

    def _send_browse(self, path, kind='video'):
        """列目录：给网页的「浏览 / 选字幕」用，返回子目录和文件（按名称排序）。

        空路径在 Windows 上返回「此电脑」：列出本机所有磁盘，前端顶部有磁盘切换条，
        可以随时切到 D 盘、移动硬盘等其它盘，不再只能从 C 盘一层层翻。
        """
        raw = clean_path(path)
        if raw in ('', '::drives') and os.name == 'nt':
            self._send_json({
                'ok': True,
                'dir': '',
                'root': True,
                'parent': '',
                'dirs': [],
                'files': [],
                'drives': list_drives(),
            })
            return
        target = raw or os.path.expanduser('~')
        # 只填了盘符（D:）也当成盘根 D:\
        if re.fullmatch(r'[A-Za-z]:', target):
            target = target + '\\'
        if not os.path.isdir(target):
            self._send_json({'ok': False, 'error': '目录不存在: ' + target}, 404)
            return
        wanted = SUB_TYPES if kind == 'sub' else (FONT_TYPES if kind == 'font' else VIDEO_TYPES)
        full = os.path.abspath(target)
        dirs, files = [], []
        try:
            with os.scandir(full) as it:
                for entry in it:
                    if entry.name.startswith('.'):
                        continue
                    try:
                        if entry.is_dir():
                            dirs.append(entry.name)
                        elif os.path.splitext(entry.name)[1].lower() in wanted:
                            files.append(entry.name)
                    except OSError:
                        continue
        except OSError as exc:
            self._send_json({'ok': False, 'error': '读不了这个目录: %s' % exc}, 500)
            return
        dirs.sort(key=str.lower)
        files.sort(key=str.lower)
        is_root = os.path.dirname(full) == full
        parent = '' if is_root else os.path.dirname(full)
        data = {
            'ok': True,
            'dir': full,
            'root': is_root,
            'parent': parent,
            'dirs': dirs,
            'files': files,
        }
        if os.name == 'nt':
            data['drives'] = list_drives()
        self._send_json(data)

    def _send_capture(self, mode, title):
        """截屏给网页：browser=当前这一屏；desktop=先把浏览器最小化再截。"""
        data, err = capture_screen(mode, title)
        if not data:
            self._send_json({'ok': False, 'error': err}, 500)
            return
        self._send_bytes(data, 'image/jpeg')

    def _find_subtitle(self, video):
        """同名的 .vtt / .srt / .ass 先找，找不到再找同前缀带语言后缀的；
        拖入的临时副本目录里字幕多半改过名，随便哪一条字幕都算（都是跟视频一起拖进来的）。"""
        if not video:
            return ''
        base = os.path.splitext(video)[0]
        for ext in SUB_TYPES:
            for cand in (base + ext, base + ext.upper()):
                if os.path.isfile(cand):
                    return cand
        folder = os.path.dirname(video)
        stem = os.path.splitext(os.path.basename(video))[0].lower()
        others = []
        try:
            with os.scandir(folder) as it:
                for entry in it:
                    name, ext = os.path.splitext(entry.name)
                    if ext.lower() in SUB_TYPES:
                        if name.lower().startswith(stem):
                            return entry.path
                        others.append(entry.path)
        except OSError:
            pass
        if others and in_drop_dir(folder):
            others.sort(key=str.lower)
            return others[0]
        return ''

    def _send_fonts(self, video):
        """列视频附近的字幕字体：fonts / sub / subtitles 子目录（auto=True，随视频自动加载）+ 同目录。"""
        folder = os.path.dirname(video) if video else ''
        self._send_json({'ok': True, 'dir': folder, 'fonts': list_fonts(video)})

    def _send_font(self, path):
        """把字体文件发给网页（FontFace 加载用）：只放行常见字体格式，允许缓存。"""
        target = clean_path(path)
        ext = os.path.splitext(target)[1].lower()
        if not target or ext not in FONT_MEDIA_TYPES or not os.path.isfile(target):
            self._send_json({'ok': False, 'error': '字体文件不存在: ' + (target or '')}, 404)
            return
        try:
            with open(target, 'rb') as f:
                body = f.read()
        except OSError as exc:
            self._send_json({'ok': False, 'error': '读不了字体: %s' % exc}, 500)
            return
        self._send_bytes(body, FONT_MEDIA_TYPES[ext], cache='public, max-age=86400')

    def _send_subtitles(self, video, sub):
        """字幕连同样式一起发：页面按字幕文件里定义的字体/颜色/描边/位置自己画。"""
        target = sub or self._find_subtitle(video)
        if not target or not os.path.isfile(target):
            self._send_json({'ok': False, 'error': '没找到外挂字幕'}, 404)
            return
        try:
            payload = build_subtitle_payload(target)
        except OSError as exc:
            self._send_json({'ok': False, 'error': '读不了字幕: %s' % exc}, 500)
            return
        if not payload['cues']:
            self._send_json({'ok': False, 'error': '这个字幕里没解析到台词'}, 422)
            return
        self._send_json(payload)

    def _send_subtitle(self, video, sub):
        """把外挂字幕统一转成 WebVTT 发给 <track>，浏览器才认。"""
        target = sub or self._find_subtitle(video)
        if not target or not os.path.isfile(target):
            self._send_json({'ok': False, 'error': '没找到外挂字幕'}, 404)
            return
        ext = os.path.splitext(target)[1].lower()
        try:
            text = _read_text(target)
        except OSError as exc:
            self._send_json({'ok': False, 'error': '读不了字幕: %s' % exc}, 500)
            return
        if ext == '.srt':
            body = _srt_to_vtt(text)
        elif ext in ('.ass', '.ssa'):
            body = _ass_to_vtt(text)
        elif text.lstrip().upper().startswith('WEBVTT'):
            body = text
        else:
            body = 'WEBVTT\n\n' + text
        data = body.encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'text/vtt; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        # 告诉页面实际用的是哪个字幕文件，按钮上直接显示名字
        self.send_header('X-Subtitle', urllib.parse.quote(os.path.basename(target)))
        self.send_header('Access-Control-Expose-Headers', 'X-Subtitle')
        self.send_header('Cache-Control', 'no-store')
        self._cors()
        self.end_headers()
        try:
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_media(self, path):
        """把本地媒体按 Range 分块发给网页的 <video>：页面里能直接播，也能拖进度。"""
        if not path or not os.path.isfile(path):
            self._send_json({'ok': False, 'error': '文件不存在: ' + (path or '')}, 404)
            return
        size = os.path.getsize(path)
        ctype = MEDIA_TYPES.get(os.path.splitext(path)[1].lower(), 'application/octet-stream')
        start, end, partial = 0, size - 1, False
        rng = self.headers.get('Range') or ''
        if rng.startswith('bytes='):
            spec = rng[6:].split(',')[0].strip()
            first, _, last = spec.partition('-')
            try:
                if first:
                    start = int(first)
                    end = int(last) if last else size - 1
                elif last:
                    start = max(0, size - int(last))
                if start >= size or start > end:
                    self.send_response(416)
                    self.send_header('Content-Range', 'bytes */%d' % size)
                    self.send_header('Content-Length', '0')
                    self._cors()
                    self.end_headers()
                    return
                partial = True
            except ValueError:
                start, end, partial = 0, size - 1, False
        length = end - start + 1
        self.send_response(206 if partial else 200)
        self.send_header('Content-Type', ctype)
        self.send_header('Accept-Ranges', 'bytes')
        self.send_header('Content-Length', str(length))
        if partial:
            self.send_header('Content-Range', 'bytes %d-%d/%d' % (start, end, size))
        self.send_header('Cache-Control', 'no-store')
        self._cors()
        self.end_headers()
        try:
            with open(path, 'rb') as f:
                f.seek(start)
                remain = length
                while remain > 0:
                    chunk = f.read(min(65536, remain))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remain -= len(chunk)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_remote_media(self, url):
        """外部视频链接：把 Range 透传给上游，再把数据原样转给网页 <video>。"""
        req = urllib.request.Request(url, headers={
            'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) QingyueBridge/1.0',
        })
        rng = self.headers.get('Range')
        if rng:
            req.add_header('Range', rng)
        try:
            upstream = urllib.request.urlopen(req, timeout=20)
        except Exception as exc:  # noqa: BLE001 - 上游什么错都当读不到处理
            self._send_json({'ok': False, 'error': '读取外部链接失败: %s' % exc}, 502)
            return
        try:
            self.send_response(upstream.getcode() or 200)
            for name in ('Content-Type', 'Content-Length', 'Content-Range', 'Accept-Ranges'):
                value = upstream.headers.get(name)
                if value:
                    self.send_header(name, value)
            self.send_header('Cache-Control', 'no-store')
            self._cors()
            self.end_headers()
            try:
                while True:
                    chunk = upstream.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass
        finally:
            try:
                upstream.close()
            except Exception:  # noqa: BLE001
                pass

    def _stream_frames(self):
        """把 frame.jpg 当作 MJPEG 流推给页面：<img src="/stream"> 就能连续显示，
        比「轮询状态 + 单独拉图」少一半往返，延迟更低、也不会一卡一卡。"""
        self.send_response(200)
        self.send_header('Content-Type', 'multipart/x-mixed-replace; boundary=frame')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self._cors()
        self.end_headers()
        self.close_connection = True
        last = None
        idle = 0.0
        try:
            while True:
                try:
                    with open(FRAME_PATH, 'rb') as f:
                        body = f.read()
                except OSError:
                    body = None
                if body and body != last:
                    last = body
                    self.wfile.write(b'--frame\r\n')
                    self.wfile.write(b'Content-Type: image/jpeg\r\n')
                    self.wfile.write(b'Content-Length: ' + str(len(body)).encode() + b'\r\n\r\n')
                    self.wfile.write(body)
                    self.wfile.write(b'\r\n')
                    idle = 0.0
                else:
                    idle += 0.05
                    # 停了这么久还没有新画面，就把连接收掉，别一直挂着
                    if idle > 15:
                        break
                time.sleep(0.05)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass

    def _send_transcode(self, path):
        """实时转码：ffmpeg 边解边转成 H.264 的碎片 MP4，直接从这条连接推给 <video>。
        浏览器不支持 HEVC/10bit/avi 这类编码时，靠它变成「实时」画面（不落盘、不卡帧）。"""
        if not path or not os.path.isfile(path):
            self._send_json({'ok': False, 'error': '文件不存在: ' + (path or '')}, 404)
            return
        ffmpeg = find_ffmpeg()
        if ffmpeg is None:
            self._send_json({'ok': False, 'error': '没找到 ffmpeg，装一个才能实时转码（winget install Gyan.FFmpeg）'}, 503)
            return
        args = [
            ffmpeg, '-hide_banner', '-loglevel', 'error',
            '-i', path,
            '-map', '0:v:0', '-map', '0:a:0?',
            '-c:v', 'libx264', '-preset', 'veryfast', '-tune', 'zerolatency',
            '-crf', '23', '-maxrate', '4M', '-bufsize', '8M',
            '-vf', "scale='min(1280,iw)':-2",
            '-c:a', 'aac', '-b:a', '128k', '-ac', '2',
            '-movflags', 'frag_keyframe+empty_moov+default_base_moof',
            '-f', 'mp4', 'pipe:1',
        ]
        try:
            proc = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                    stderr=subprocess.DEVNULL, shell=False)
        except OSError as exc:
            self._send_json({'ok': False, 'error': '启动 ffmpeg 失败: %s' % exc}, 500)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'video/mp4')
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self._cors()
        self.end_headers()
        self.close_connection = True
        try:
            while True:
                chunk = proc.stdout.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)
        except (BrokenPipeError, ConnectionResetError, OSError):
            pass
        finally:
            try:
                proc.kill()
            except OSError:
                pass

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header('Content-Length', '0')
        self._cors()
        self.end_headers()

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path.rstrip('/') or '/'
        query = urllib.parse.parse_qs(parsed.query)
        if route == '/upload':
            self._send_upload((query.get('name') or [''])[0], (query.get('folder') or [''])[0])
            return
        self.close_connection = True
        self._send_json({'ok': False, 'error': '未知接口: ' + route}, 404)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path.rstrip('/') or '/'
        query = urllib.parse.parse_qs(parsed.query)

        if route == '/open':
            path = clean_path((query.get('path') or [''])[0])
            try:
                start = float((query.get('start') or ['0'])[0] or 0)
            except ValueError:
                start = 0.0
            ok, payload = open_media(path, start)
            self._send_json(payload)
            return

        if route == '/status':
            self._send_json(read_status())
            return

        if route == '/locate':
            raw_dirs = (query.get('dirs') or [''])[0]
            try:
                dirs = json.loads(raw_dirs) if raw_dirs else []
            except ValueError:
                dirs = []
            if not isinstance(dirs, list):
                dirs = []
            found = locate_original_file(
                (query.get('name') or [''])[0],
                (query.get('size') or ['0'])[0],
                (query.get('mtime') or ['0'])[0],
                dirs[:12],
            )
            self._send_json({'ok': True, 'found': bool(found), 'path': found})
            return

        if route == '/stat':
            path = clean_path((query.get('path') or [''])[0])
            self._send_json({'ok': True, 'path': path, 'exists': bool(path) and os.path.isfile(path)})
            return

        if route == '/events':
            self._send_events()
            return

        if route == '/frame':
            try:
                with open(FRAME_PATH, 'rb') as f:
                    body = f.read()
            except OSError:
                self._send_bytes(b'frame not ready', 'text/plain; charset=utf-8', 404)
                return
            self._send_bytes(body, 'image/jpeg')
            return

        if route == '/transcode':
            self._send_transcode(clean_path((query.get('path') or [''])[0]))
            return

        if route == '/stream':
            self._stream_frames()
            return

        if route == '/media':
            path = clean_path((query.get('path') or [''])[0])
            if path.lower().startswith('http://') or path.lower().startswith('https://'):
                self._send_remote_media(path)
            else:
                self._send_media(path)
            return

        if route == '/browse':
            self._send_browse((query.get('dir') or [''])[0], (query.get('kind') or ['video'])[0])
            return

        if route == '/capture':
            self._send_capture((query.get('mode') or ['browser'])[0],
                               (query.get('title') or [''])[0])
            return

        if route == '/subtitle':
            self._send_subtitle(clean_path((query.get('path') or [''])[0]), (query.get('file') or [''])[0])
            return

        if route == '/subtitles':
            self._send_subtitles(clean_path((query.get('path') or [''])[0]), (query.get('file') or [''])[0])
            return

        if route == '/subtitles/list':
            video_path = clean_path((query.get('path') or [''])[0])
            files = list_subtitles(video_path)
            self._send_json({
                'ok': True,
                'files': [{'file': p, 'name': os.path.basename(p)} for p in files],
            })
            return

        if route == '/fonts':
            self._send_fonts(clean_path((query.get('path') or [''])[0]))
            return

        if route == '/font':
            self._send_font(clean_path((query.get('path') or [''])[0]))
            return

        if route == '/cmd':
            cmd = (query.get('c') or [''])[0].strip().lower()
            raw_v = (query.get('v') or [''])[0].strip()
            try:
                v = float(raw_v) if raw_v else 0.0
            except ValueError:
                v = 0.0
            if cmd == 'pause':
                append_cmd('pause')
                self._send_json({'ok': True, 'cmd': 'pause'})
                return
            if cmd == 'play':
                append_cmd('play')
                self._send_json({'ok': True, 'cmd': 'play'})
                return
            if cmd == 'seek':
                if v == int(v):
                    line = 'seek ' + str(int(v))
                else:
                    line = 'seek ' + str(v)
                append_cmd(line)
                self._send_json({'ok': True, 'cmd': line})
                return
            if cmd == 'quit':
                append_cmd('quit')
                self._send_json({'ok': True, 'cmd': 'quit'})
                return
            self._send_json({'ok': False, 'error': '未知指令: ' + cmd})
            return

        if route == '/close':
            try:
                append_cmd('quit')
            except OSError:
                pass
            time.sleep(0.15)
            stop_mpv()
            # 只有「明确关掉视频」才带走拖入临时副本；切模式时的 /close 可能马上还要接着播这份文件
            if (query.get('clean') or [''])[0] not in ('', '0', 'false'):
                clean_drop()
            self._send_json({'ok': True})
            return

        self._send_json({'ok': False, 'error': '未知接口: ' + route}, 404)


def main():
    os.makedirs(STATE_DIR, exist_ok=True)
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.daemon_threads = True
    print('mpv bridge on http://%s:%d' % (HOST, PORT), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_mpv()
        server.server_close()


if __name__ == '__main__':
    main()
