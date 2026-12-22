"""清月一起看：本机 mpv 桥接服务（仅标准库）。

网页通过 http://127.0.0.1:8091 调用本机 mpv 播放视频，
并定时把当前画面截图成 jpg 供网页查询进度 / 暂停 / 跳转。
"""

import base64
import ctypes
import glob
import json
import os
import re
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

# 音乐控制台列的音频格式
AUDIO_TYPES = {
    '.mp3', '.flac', '.wav', '.m4a', '.aac', '.ogg', '.opus', '.wma', '.ape',
}

# foobar2000：只用来转发播放指令（没有插件读不到曲目/进度）
FOOBAR_CANDIDATES = (
    r'D:\Program Files\foobar2000\foobar2000.exe',
    r'C:\Program Files\foobar2000\foobar2000.exe',
    r'C:\Program Files (x86)\foobar2000\foobar2000.exe',
)
FOOBAR_COMMANDS = {'play', 'pause', 'playpause', 'next', 'prev', 'stop'}

# 外挂字幕：/subtitle 转成 WebVTT（旧链路），/subtitles 直接返回样式表 + 台词给页面自己画
SUB_TYPES = ('.vtt', '.srt', '.ass', '.ssa')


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


def find_foobar():
    """找 foobar2000：只认约定路径，找到就能转发播放指令。"""
    for cand in FOOBAR_CANDIDATES:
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
    exact.sort()
    related.sort()
    return exact + related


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


def open_media(path, start=0.0):
    """启动（或重启）mpv 播放 path（可选从 start 秒开始）。返回 (ok, payload)。"""
    global _mpv_proc
    path = (path or '').strip()
    if not path:
        return False, {'ok': False, 'error': '缺少 path 参数'}

    is_url = path.lower().startswith('http://') or path.lower().startswith('https://')
    if not is_url and not os.path.isfile(path):
        return False, {'ok': False, 'error': '文件不存在: ' + path}

    mpv = find_mpv()
    if mpv is None:
        return False, {'ok': False, 'error': '未找到 mpv 可执行文件'}

    stop_mpv()
    clear_state()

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
    return True, {'ok': True, 'file': name, 'mpv': mpv}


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


class Handler(BaseHTTPRequestHandler):
    server_version = 'QingyueMpv/1.0'
    protocol_version = 'HTTP/1.1'

    def log_message(self, fmt, *args):
        pass

    def _cors(self):
        self.send_header('Access-Control-Allow-Origin', '*')
        self.send_header('Access-Control-Allow-Methods', 'GET, OPTIONS')
        self.send_header('Access-Control-Allow-Headers', '*')

    def _send_bytes(self, body, content_type, code=200, no_store=True):
        self.send_response(code)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        if no_store:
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
        """列目录：给网页的「浏览 / 选字幕」用，返回子目录和文件（按名称排序）。"""
        target = (path or '').strip() or os.path.expanduser('~')
        if not os.path.isdir(target):
            self._send_json({'ok': False, 'error': '目录不存在: ' + target}, 404)
            return
        wanted = SUB_TYPES if kind == 'sub' else (AUDIO_TYPES if kind == 'audio' else VIDEO_TYPES)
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
        parent = os.path.dirname(full)
        self._send_json({
            'ok': True,
            'dir': full,
            'parent': parent if parent and parent != full else '',
            'dirs': dirs,
            'files': files,
        })

    def _send_capture(self, mode, title):
        """截屏给网页：browser=当前这一屏；desktop=先把浏览器最小化再截。"""
        data, err = capture_screen(mode, title)
        if not data:
            self._send_json({'ok': False, 'error': err}, 500)
            return
        self._send_bytes(data, 'image/jpeg')

    def _send_foobar(self, cmd):
        """把一条指令转给 foobar2000（走它自己的命令行参数）。
        只能控制播放/暂停/上下曲/停止；曲目名和进度读不回来（要装 foo_httpcontrol 之类插件）。"""
        exe = find_foobar()
        cmd = (cmd or '').strip().lower()
        if not exe:
            self._send_json({'ok': False, 'found': False, 'error': '没找到 foobar2000'})
            return
        if cmd not in FOOBAR_COMMANDS:
            self._send_json({'ok': False, 'found': True, 'error': '不支持的指令: ' + cmd}, 400)
            return
        try:
            subprocess.Popen([exe, '/' + cmd], stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, shell=False)
        except OSError as exc:
            self._send_json({'ok': False, 'found': True, 'error': str(exc)}, 500)
            return
        self._send_json({'ok': True, 'found': True, 'command': cmd})

    def _find_subtitle(self, video):
        """同名的 .vtt / .srt / .ass 先找，找不到再找同前缀带语言后缀的。"""
        if not video:
            return ''
        base = os.path.splitext(video)[0]
        for ext in SUB_TYPES:
            for cand in (base + ext, base + ext.upper()):
                if os.path.isfile(cand):
                    return cand
        folder = os.path.dirname(video)
        stem = os.path.splitext(os.path.basename(video))[0].lower()
        try:
            with os.scandir(folder) as it:
                for entry in it:
                    name, ext = os.path.splitext(entry.name)
                    if ext.lower() in SUB_TYPES and name.lower().startswith(stem):
                        return entry.path
        except OSError:
            pass
        return ''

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

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path.rstrip('/') or '/'
        query = urllib.parse.parse_qs(parsed.query)

        if route == '/open':
            path = (query.get('path') or [''])[0]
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
            self._send_transcode((query.get('path') or [''])[0])
            return

        if route == '/stream':
            self._stream_frames()
            return

        if route == '/media':
            path = (query.get('path') or [''])[0]
            if path.lower().startswith('http://') or path.lower().startswith('https://'):
                self._send_remote_media(path)
            else:
                self._send_media(path)
            return

        if route == '/browse':
            self._send_browse((query.get('dir') or [''])[0], (query.get('kind') or ['video'])[0])
            return

        if route == '/foobar':
            self._send_foobar((query.get('c') or [''])[0])
            return

        if route == '/capture':
            self._send_capture((query.get('mode') or ['browser'])[0],
                               (query.get('title') or [''])[0])
            return

        if route == '/subtitle':
            self._send_subtitle((query.get('path') or [''])[0], (query.get('file') or [''])[0])
            return

        if route == '/subtitles':
            self._send_subtitles((query.get('path') or [''])[0], (query.get('file') or [''])[0])
            return

        if route == '/subtitles/list':
            video_path = (query.get('path') or [''])[0]
            files = list_subtitles(video_path)
            self._send_json({
                'ok': True,
                'files': [{'file': p, 'name': os.path.basename(p)} for p in files],
            })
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
