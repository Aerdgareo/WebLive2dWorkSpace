"""
音乐桥接服务（独立于 mpv）：端口 8092

给网页的「音乐控制台」用，纯标准库，不会拉起 mpv：
- GET /status                       健康检查
- GET /browse?dir=                  列目录（子目录 + 音频文件）
- GET /media?path=                  按 Range 分块发本地音频，<audio> 能直接播、能拖进度
- GET /cover?path=                  取当前曲目的专辑封面（FLAC PICTURE / MP3 APIC / M4A covr，
                                    没有内嵌就找同目录的 cover / folder / front 等图片）
- GET /foobar/state                 foobar2000 当前状态（走 Beefweb 组件 8880 的 HTTP API）
- POST /foobar/start                没在运行就拉起本机 foobar2000，等 Beefweb 的 8880 通；已在运行则把窗口弹到前台
- POST /foobar/show                 把本机 foobar2000 的主窗口恢复并弹到前台（最小化 / 隐藏时也能叫出来）
- POST /foobar/hide                 把本机 foobar2000 的主窗口最小化到任务栏（进程和 Beefweb 留在后台）
- POST /foobar/pause-hide            切到网页播放：暂停 foobar2000（如果在播）并把它的窗口最小化到任务栏
- GET /foobar?c=                    转发播放指令给 foobar2000（play/pause/playpause/next/prev/stop）
                                    优先走 Beefweb HTTP API；没装 Beefweb 时退回 foobar2000.exe /指令
"""

import json
import os
import subprocess
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST = '127.0.0.1'
PORT = 8092

# /browse?dir=::thispc 的「此电脑」：列出本机磁盘，再往下一级就是各盘根目录
THIS_PC = '::thispc'

# foobar2000 的 Beefweb 组件（foo_beefweb，装在 user-components-x64）默认监听 8880
BEEFWEB_URL = 'http://127.0.0.1:8880'

# 控制台指令 → Beefweb 的播放控制接口
BEEFWEB_ACTIONS = {
    'play': '/api/player/play',
    'pause': '/api/player/pause',
    'playpause': '/api/player/play-pause',
    'next': '/api/player/next',
    'prev': '/api/player/previous',
    'stop': '/api/player/stop',
}

# 音乐控制台列的音频格式
AUDIO_TYPES = {
    '.mp3', '.flac', '.wav', '.m4a', '.aac', '.ogg', '.opus', '.wma', '.ape',
}

# /media 回给浏览器的 Content-Type；认不出来的按二进制流发
MEDIA_TYPES = {
    '.mp3': 'audio/mpeg', '.m4a': 'audio/mp4', '.aac': 'audio/aac',
    '.wav': 'audio/wav', '.flac': 'audio/flac', '.ogg': 'audio/ogg',
    '.opus': 'audio/ogg', '.wma': 'audio/x-ms-wma', '.ape': 'audio/x-ape',
}

# /cover 回给浏览器的图片类型
IMAGE_TYPES = {
    '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.png': 'image/png',
    '.webp': 'image/webp', '.gif': 'image/gif', '.bmp': 'image/bmp',
}

# 没有内嵌封面时，按这个顺序找音频同目录里的封面图（也找和音频同名的图片）
COVER_DIR_NAMES = ('cover', 'folder', 'front', 'album', 'albumart', 'artwork', 'art')

# foobar2000：只用来转发播放指令（没有插件读不到曲目/进度）
FOOBAR_CANDIDATES = (
    r'D:\Program Files\foobar2000\foobar2000.exe',
    r'C:\Program Files\foobar2000\foobar2000.exe',
    r'C:\Program Files (x86)\foobar2000\foobar2000.exe',
)
FOOBAR_COMMANDS = {'play', 'pause', 'playpause', 'next', 'prev', 'stop'}


def find_foobar():
    """找 foobar2000：只认约定路径，找到就能转发播放指令。"""
    for cand in FOOBAR_CANDIDATES:
        if os.path.isfile(cand):
            return cand
    return None


def find_foobar_window():
    """找本机 foobar2000 的主窗口句柄（隐藏 / 最小化时也能找到），找不到返回 None。"""
    if os.name != 'nt':
        return None
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    PROCESS_QUERY_LIMITED_INFORMATION = 0x1000

    kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel32.OpenProcess.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.QueryFullProcessImageNameW.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.LPWSTR, ctypes.POINTER(wintypes.DWORD)]
    kernel32.QueryFullProcessImageNameW.restype = wintypes.BOOL
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetWindowThreadProcessId.restype = wintypes.DWORD
    user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsWindowVisible.restype = wintypes.BOOL
    user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int

    def is_foobar_pid(pid):
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return False
        try:
            buf = ctypes.create_unicode_buffer(1024)
            size = wintypes.DWORD(1024)
            if kernel32.QueryFullProcessImageNameW(handle, 0, buf, ctypes.byref(size)):
                return buf.value.lower().endswith('foobar2000.exe')
            return False
        finally:
            kernel32.CloseHandle(handle)

    found = []

    @ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    def enum_proc(hwnd, lparam):
        pid = wintypes.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        length = user32.GetWindowTextLengthW(hwnd)
        if is_foobar_pid(pid.value) and length > 0:
            title = ctypes.create_unicode_buffer(length + 1)
            user32.GetWindowTextW(hwnd, title, length + 1)
            found.append((hwnd, bool(user32.IsWindowVisible(hwnd)), title.value))
        return True

    user32.EnumWindows(enum_proc, 0)
    if not found:
        return None
    # 主窗口标题带 [foobar2000]，优先它；同组里优先可见的（最小化 / 隐藏时窗口仍在）
    main = [item for item in found if 'foobar2000' in item[2].lower()]
    pool = main or found
    visible = [item for item in pool if item[1]]
    return (visible or pool)[0][0]


def ensure_foobar_on_screen(hwnd):
    """foobar 窗口如果整个落在可见桌面之外（比如以前接副屏、现在副屏不在了），挪回主屏居中。"""
    if os.name != 'nt' or not hwnd:
        return False
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32

    class WINDOWPLACEMENT(ctypes.Structure):
        _fields_ = [
            ('length', wintypes.UINT),
            ('flags', wintypes.UINT),
            ('showCmd', wintypes.UINT),
            ('ptMinPosition', wintypes.POINT),
            ('ptMaxPosition', wintypes.POINT),
            ('rcNormalPosition', wintypes.RECT),
        ]

    placement = WINDOWPLACEMENT()
    placement.length = ctypes.sizeof(WINDOWPLACEMENT)
    if user32.GetWindowPlacement(hwnd, ctypes.byref(placement)):
        rect = placement.rcNormalPosition
    else:
        rect = wintypes.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(rect))
    w = max(320, rect.right - rect.left)
    h = max(240, rect.bottom - rect.top)
    vx = user32.GetSystemMetrics(76)   # SM_XVIRTUALSCREEN
    vy = user32.GetSystemMetrics(77)
    vw = user32.GetSystemMetrics(78)
    vh = user32.GetSystemMetrics(79)
    # 只要窗口还有一小块落在虚拟桌面里就不动它
    if rect.right > vx + 40 and rect.left < vx + vw - 40 and rect.bottom > vy + 40 and rect.top < vy + vh - 40:
        return False
    work = wintypes.RECT()
    if not user32.SystemParametersInfoW(0x0030, 0, ctypes.byref(work), 0):
        work = wintypes.RECT(0, 0, vx + vw, vy + vh)
    ww = work.right - work.left
    wh = work.bottom - work.top
    nw = min(w, max(480, ww - 80))
    nh = min(h, max(360, wh - 80))
    x = work.left + max(0, (ww - nw) // 2)
    y = work.top + max(0, (wh - nh) // 2)
    user32.SetWindowPos(hwnd, 0, x, y, nw, nh, 0x0004 | 0x0010)   # SWP_NOZORDER | SWP_NOACTIVATE
    return True


def show_foobar_window():
    """把本机 foobar2000 的主窗口恢复并弹到前台（最小化到任务栏 / 隐藏时都能叫出来）。"""
    if os.name != 'nt':
        return False
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsWindowVisible.restype = wintypes.BOOL
    user32.IsIconic.argtypes = [wintypes.HWND]
    user32.IsIconic.restype = wintypes.BOOL
    user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
    user32.ShowWindow.restype = wintypes.BOOL
    user32.SetForegroundWindow.argtypes = [wintypes.HWND]
    user32.SetForegroundWindow.restype = wintypes.BOOL
    user32.BringWindowToTop.argtypes = [wintypes.HWND]
    user32.BringWindowToTop.restype = wintypes.BOOL
    user32.SwitchToThisWindow.argtypes = [wintypes.HWND, wintypes.BOOL]
    user32.SwitchToThisWindow.restype = None
    user32.GetForegroundWindow.restype = wintypes.HWND
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetWindowThreadProcessId.restype = wintypes.DWORD
    user32.AttachThreadInput.argtypes = [wintypes.DWORD, wintypes.DWORD, wintypes.BOOL]
    user32.AttachThreadInput.restype = wintypes.BOOL
    user32.PostMessageW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
    user32.PostMessageW.restype = wintypes.BOOL

    hwnd = find_foobar_window()
    if not hwnd:
        return False
    # 先像点任务栏那样发 SC_RESTORE，再显式 ShowWindow，兼容最小化 / 隐藏 / 被挡住
    user32.PostMessageW(hwnd, 0x0112, 0xF120, 0)
    user32.ShowWindow(hwnd, 9)       # SW_RESTORE
    if user32.IsIconic(hwnd):
        user32.ShowWindow(hwnd, 9)
    if not user32.IsWindowVisible(hwnd):
        user32.ShowWindow(hwnd, 5)   # SW_SHOW
    # 窗口被记在屏幕外（副屏拔了 / 坐标跑到负值）时先挪回主屏，否则“打开了”也看不见
    ensure_foobar_on_screen(hwnd)

    # 借用前台窗口的输入线程，保证 SetForegroundWindow 真能把 foobar 提到最前
    fg = user32.GetForegroundWindow()
    cur = kernel32.GetCurrentThreadId()
    fg_tid = user32.GetWindowThreadProcessId(fg, ctypes.byref(wintypes.DWORD(0))) if fg else 0
    attached = False
    if fg_tid and fg_tid != cur:
        attached = bool(user32.AttachThreadInput(cur, fg_tid, True))
    try:
        user32.BringWindowToTop(hwnd)
        user32.SetForegroundWindow(hwnd)
        try:
            user32.SwitchToThisWindow(hwnd, True)
        except Exception:
            pass
    finally:
        if attached:
            user32.AttachThreadInput(cur, fg_tid, False)
    return bool(user32.IsWindowVisible(hwnd)) and not bool(user32.IsIconic(hwnd))


def hide_foobar_window():
    """把 foobar2000 主窗口最小化到任务栏（切到网页播放时用，进程和 Beefweb 仍留在后台）。"""
    if os.name != 'nt':
        return False
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    user32.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
    user32.ShowWindow.restype = wintypes.BOOL
    hwnd = find_foobar_window()
    if not hwnd:
        return False
    # 最小化前先把屏幕外的窗口位置挪回主屏，这样用户点任务栏恢复时也能看见
    ensure_foobar_on_screen(hwnd)
    user32.ShowWindow(hwnd, 6)       # SW_MINIMIZE：最小化到任务栏，任务栏按钮保留
    return True


def beefweb_request(path, method='GET', body=None, timeout=1.5):
    """调 Beefweb 的 HTTP API，返回解析后的 JSON；连不上 / 出错抛异常。"""
    data = None
    headers = {}
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        headers['Content-Type'] = 'application/json'
    req = urllib.request.Request(BEEFWEB_URL + path, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
    return json.loads(raw.decode('utf-8')) if raw else None


def beefweb_state():
    """读 foobar2000 当前状态：曲目 / 播放状态 / 进度。Beefweb 没起来时返回 None。"""
    # Beefweb 的 columns 是 foobar2000 标题格式化表达式：必须写成 %title% 这种带 % 的，
    # 直接写 title,artist 会被当普通文本原样返回（界面就只显示 title — artist）
    try:
        data = beefweb_request('/api/player?columns=%25title%25,%25artist%25,%25album%25,%25length%25')
    except Exception:
        return None
    player = (data or {}).get('player') or {}
    active = player.get('activeItem') or {}
    columns = active.get('columns') or []
    while len(columns) < 4:
        columns.append('')
    duration = float(active.get('duration') or 0)
    if duration <= 0 and columns[3]:
        try:
            duration = float(columns[3])
        except ValueError:
            # 标题格式化返回的 %length% 是 3:54 这种 mm:ss
            try:
                duration = 0.0
                for part in str(columns[3]).split(':'):
                    duration = duration * 60 + float(part)
            except ValueError:
                duration = 0.0
    return {
        'reachable': True,
        'state': player.get('playbackState') or 'stopped',
        'title': columns[0] or '',
        'artist': columns[1] or '',
        'album': columns[2] or '',
        'position': round(float(active.get('position') or 0), 2),
        'duration': round(duration, 2),
        'index': active.get('index', -1),
    }


def sniff_image_type(data):
    """按文件头判断图片类型，认不出来返回空串。"""
    if data[:3] == b'\xff\xd8\xff':
        return 'image/jpeg'
    if data[:8] == b'\x89PNG\r\n\x1a\n':
        return 'image/png'
    if data[:4] == b'GIF8':
        return 'image/gif'
    if data[:4] == b'RIFF' and data[8:12] == b'WEBP':
        return 'image/webp'
    if data[:2] == b'BM':
        return 'image/bmp'
    return ''


def flac_cover(path):
    """读 FLAC 的 PICTURE 元数据块（type 6），优先 front cover（type 3）。"""
    try:
        f = open(path, 'rb')
    except OSError:
        return None
    with f:
        if f.read(4) != b'fLaC':
            return None
        first, front = None, None
        while True:
            head = f.read(4)
            if len(head) < 4:
                break
            last = head[0] & 0x80
            btype = head[0] & 0x7f
            length = int.from_bytes(head[1:4], 'big')
            if btype == 6:
                body = f.read(length)
                if len(body) >= 32:
                    pic_type = int.from_bytes(body[0:4], 'big')
                    mime_len = int.from_bytes(body[4:8], 'big')
                    pos = 8 + mime_len
                    if pos + 4 <= len(body):
                        desc_len = int.from_bytes(body[pos:pos + 4], 'big')
                        pos += 4 + desc_len + 16  # 跳过描述 + 宽高深色数
                        if pos + 4 <= len(body):
                            data_len = int.from_bytes(body[pos:pos + 4], 'big')
                            pic = body[pos + 4:pos + 4 + data_len]
                            if pic:
                                got = (pic, sniff_image_type(pic) or 'image/jpeg')
                                if pic_type == 3:
                                    front = got
                                    break
                                if first is None:
                                    first = got
            if last:
                break
            try:
                f.seek(length, 1)
            except OSError:
                break
        return front or first


def _skip_id3_text(data, pos, enc):
    """按 ID3 文本编码跳过描述字段：UTF-16（带 BOM）找对齐的双 0，其余找单 0。"""
    if enc in (1, 2):
        i = pos
        while i + 1 < len(data):
            if data[i] == 0 and data[i + 1] == 0:
                return i + 2
            i += 2
        return len(data)
    idx = data.find(b'\x00', pos)
    return len(data) if idx < 0 else idx + 1


def id3_cover(path):
    """读 MP3 的 ID3v2 标签里的 APIC（v2.3/v2.4）或 PIC（v2.2）封面帧。"""
    try:
        f = open(path, 'rb')
    except OSError:
        return None
    with f:
        head = f.read(10)
        if len(head) < 10 or head[:3] != b'ID3':
            return None
        ver = head[3]
        size = ((head[6] & 0x7f) << 21) | ((head[7] & 0x7f) << 14) | ((head[8] & 0x7f) << 7) | (head[9] & 0x7f)
        tag = f.read(min(size, 32 * 1024 * 1024))
    pos = 0
    while pos + 6 <= len(tag):
        if ver == 2:
            fid = tag[pos:pos + 3]
            if not fid.strip(b'\x00'):
                break
            flen = int.from_bytes(tag[pos + 3:pos + 6], 'big')
            body = tag[pos + 6:pos + 6 + flen]
            pos += 6 + flen
            if fid == b'PIC' and len(body) > 5:
                fmt = body[1:4].decode('latin1', 'ignore').strip().lower()
                enc = body[0]
                start = _skip_id3_text(body, 5, enc)
                pic = body[start:]
                if pic:
                    mime = 'image/png' if fmt.startswith('png') else 'image/jpeg'
                    return pic, sniff_image_type(pic) or mime
            continue
        fid = tag[pos:pos + 4]
        if not fid.strip(b'\x00'):
            break
        if ver == 4:
            b = tag[pos + 4:pos + 8]
            flen = ((b[0] & 0x7f) << 21) | ((b[1] & 0x7f) << 14) | ((b[2] & 0x7f) << 7) | (b[3] & 0x7f)
        else:
            flen = int.from_bytes(tag[pos + 4:pos + 8], 'big')
        body = tag[pos + 10:pos + 10 + flen]
        pos += 10 + flen
        if fid == b'APIC' and len(body) > 4:
            enc = body[0]
            mime_end = body.find(b'\x00', 1)
            if mime_end < 0:
                continue
            mime = body[1:mime_end].decode('latin1', 'ignore').strip().lower()
            # 跳过 MIME 结尾 0 + 图片类型 1 字节，再跳过描述
            start = _skip_id3_text(body, mime_end + 2, enc)
            pic = body[start:]
            if pic:
                return pic, sniff_image_type(pic) or mime or 'image/jpeg'
    return None


def _iter_mp4_atoms(f, start, end):
    """遍历 MP4/M4A 的 atom 列表，产出 (类型, 内容起点, 内容终点)。"""
    pos = start
    while pos + 8 <= end:
        f.seek(pos)
        head = f.read(8)
        if len(head) < 8:
            break
        size = int.from_bytes(head[:4], 'big')
        typ = head[4:8]
        hdr = 8
        if size == 1:
            ext = f.read(8)
            if len(ext) < 8:
                break
            size = int.from_bytes(ext, 'big')
            hdr = 16
        elif size == 0:
            size = end - pos
        if size < hdr:
            break
        yield typ, pos + hdr, min(pos + size, end)
        pos += size


def mp4_cover(path):
    """读 M4A/MP4 里 moov/udta/meta/ilst/covr 的 data atom 封面。"""
    def find_covr(f, start, end):
        for typ, body, nxt in _iter_mp4_atoms(f, start, end):
            if typ == b'covr':
                for t2, b2, n2 in _iter_mp4_atoms(f, body, nxt):
                    if t2 == b'data' and n2 - b2 > 8:
                        f.seek(b2)
                        payload = f.read(n2 - b2)
                        data = payload[8:]  # version/flags(4) + locale(4)
                        if data:
                            return data
            elif typ in (b'moov', b'udta', b'ilst'):
                got = find_covr(f, body, nxt)
                if got:
                    return got
            elif typ == b'meta':
                got = find_covr(f, body + 4, nxt)  # meta 是 fullbox，前 4 字节是 version/flags
                if got:
                    return got
        return None
    try:
        with open(path, 'rb') as f:
            size = os.path.getsize(path)
            data = find_covr(f, 0, size)
    except OSError:
        return None
    if not data:
        return None
    return data, sniff_image_type(data) or 'image/jpeg'


def dir_cover(path):
    """找音频同目录里的封面图：先看和音频同名的图片，再看 cover/folder/front 等常见名。"""
    folder = os.path.dirname(path)
    try:
        names = os.listdir(folder)
    except OSError:
        return None
    images = {}
    for name in names:
        stem, ext = os.path.splitext(name)
        if ext.lower() in IMAGE_TYPES:
            images.setdefault(stem.lower(), name)
    candidates = [os.path.splitext(os.path.basename(path))[0].lower()] + list(COVER_DIR_NAMES)
    for key in candidates:
        name = images.get(key)
        if not name:
            continue
        full = os.path.join(folder, name)
        try:
            with open(full, 'rb') as f:
                data = f.read(8 * 1024 * 1024)
        except OSError:
            continue
        if data:
            return data, IMAGE_TYPES[os.path.splitext(name)[1].lower()]
    return None


def extract_cover(path):
    """取专辑封面：优先音频内嵌（FLAC/MP3/M4A），没有就找同目录的封面图片。"""
    ext = os.path.splitext(path)[1].lower()
    try:
        if ext == '.flac':
            got = flac_cover(path)
        elif ext == '.mp3':
            got = id3_cover(path)
        elif ext in ('.m4a', '.mp4', '.aac'):
            got = mp4_cover(path)
        else:
            got = None
    except Exception:
        got = None
    if got:
        return got
    return dir_cover(path)


class Handler(BaseHTTPRequestHandler):
    server_version = 'QingyueMusic/1.0'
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

    def _send_browse(self, path):
        """列目录：子目录 + 音频文件（按名称排序），给音乐控制台逐级点选用。
        dir=::thispc 时返回本机磁盘列表（「此电脑」），dir 为空时从用户主目录开始。"""
        target = (path or '').strip()
        if target == THIS_PC:
            drives = [letter + ':\\' for letter in 'ABCDEFGHIJKLMNOPQRSTUVWXYZ'
                      if os.path.isdir(letter + ':\\')]
            self._send_json({'ok': True, 'dir': THIS_PC, 'parent': '',
                             'dirs': drives, 'files': [], 'special': 'thispc'})
            return
        if not target:
            target = os.path.expanduser('~')
        if not os.path.isdir(target):
            self._send_json({'ok': False, 'error': '目录不存在: ' + target}, 404)
            return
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
                        elif os.path.splitext(entry.name)[1].lower() in AUDIO_TYPES:
                            files.append(entry.name)
                    except OSError:
                        continue
        except OSError as exc:
            self._send_json({'ok': False, 'error': '读不了这个目录: %s' % exc}, 500)
            return
        dirs.sort(key=str.lower)
        files.sort(key=str.lower)
        parent = os.path.dirname(full)
        # 磁盘根目录（如 E:\）的上一级是「此电脑」，不是空
        if len(full) == 3 and full[1:] == ':\\':
            parent = THIS_PC
        elif not parent or parent == full:
            parent = ''
        self._send_json({
            'ok': True,
            'dir': full,
            'parent': parent,
            'dirs': dirs,
            'files': files,
        })

    def _send_media(self, path):
        """把本地音频按 Range 分块发给网页的 <audio>：能直接播，也能拖进度。"""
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

    def _send_cover(self, path):
        """把当前曲目的专辑封面发给音乐面板；没有封面回 404，前端显示 ♪ 占位。"""
        if not path or not os.path.isfile(path):
            self._send_json({'ok': False, 'error': '文件不存在: ' + (path or '')}, 404)
            return
        got = extract_cover(path)
        if not got:
            self._send_json({'ok': False, 'error': '没有专辑封面'}, 404)
            return
        data, ctype = got
        self._send_bytes(data, ctype)

    def _send_foobar_state(self):
        """foobar2000 当前状态：装了 Beefweb 组件就能读到曲名 / 歌手 / 播放状态 / 进度。"""
        state = beefweb_state()
        if state is None:
            self._send_json({'ok': False, 'reachable': False, 'error': 'Beefweb 没连上（确认 foobar2000 已启动并装了 foo_beefweb）'})
            return
        payload = {'ok': True}
        payload.update(state)
        self._send_json(payload)

    def _send_foobar_start(self):
        """启动 foobar2000（音乐面板发现 Beefweb 连不上时点「启动 foobar2000」）。
        用 DETACHED_PROCESS 独立拉起，不随本服务/终端退出；起来后等 Beefweb 的 8880 通。"""
        if beefweb_state() is not None:
            shown = show_foobar_window()
            self._send_json({'ok': True, 'started': False, 'running': True, 'shown': shown,
                             'message': 'foobar2000 已经在运行，已把窗口弹到前台' if shown else 'foobar2000 已经在运行'})
            return
        exe = find_foobar()
        if not exe:
            self._send_json({'ok': False, 'running': False, 'error': '没找到 foobar2000（D:\\Program Files\\foobar2000\\foobar2000.exe）'})
            return
        flags = getattr(subprocess, 'DETACHED_PROCESS', 0) | getattr(subprocess, 'CREATE_NEW_PROCESS_GROUP', 0)
        try:
            subprocess.Popen([exe], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                             stderr=subprocess.DEVNULL, close_fds=True, creationflags=flags)
        except OSError as exc:
            self._send_json({'ok': False, 'running': False, 'error': str(exc)}, 500)
            return
        for _ in range(24):
            time.sleep(0.5)
            if beefweb_state() is not None:
                self._send_json({'ok': True, 'started': True, 'running': True, 'message': 'foobar2000 已启动'})
                return
        self._send_json({'ok': True, 'started': True, 'running': False,
                         'message': 'foobar2000 进程起来了，但 Beefweb 的 8880 还没通（确认组件装好了）'})

    def _send_foobar_show(self):
        """把 foobar2000 主窗口叫出来（切到 foobar 播放后窗口最小化 / 藏到托盘时用）。"""
        if show_foobar_window():
            self._send_json({'ok': True, 'shown': True, 'message': '已把 foobar2000 窗口弹到前台'})
        else:
            self._send_json({'ok': False, 'shown': False, 'error': '没找到 foobar2000 窗口（确认它正在运行）'})

    def _send_foobar_hide(self):
        """把 foobar2000 主窗口最小化到任务栏（切到网页播放时用）。"""
        if hide_foobar_window():
            self._send_json({'ok': True, 'hidden': True, 'message': '已把 foobar2000 最小化到任务栏'})
        else:
            self._send_json({'ok': False, 'hidden': False, 'error': '没找到 foobar2000 窗口（确认它正在运行）'})

    def _send_foobar_pause_hide(self):
        """切到网页播放：foobar2000 如果正在播就暂停，并把它的窗口最小化到任务栏。"""
        paused = False
        state = beefweb_state()
        if state and state.get('state') == 'playing':
            try:
                beefweb_request(BEEFWEB_ACTIONS['pause'], method='POST', body={})
                paused = True
            except Exception:
                paused = False
        hidden = hide_foobar_window()
        self._send_json({'ok': True, 'paused': paused, 'hidden': hidden})

    def _send_foobar(self, cmd):
        """把一条指令转给 foobar2000：优先走 Beefweb HTTP API，没装 Beefweb 再退回 foobar2000.exe /指令。"""
        cmd = (cmd or '').strip().lower()
        if cmd not in FOOBAR_COMMANDS:
            self._send_json({'ok': False, 'error': '不支持的指令: ' + cmd}, 400)
            return
        try:
            beefweb_request(BEEFWEB_ACTIONS[cmd], method='POST', body={})
            self._send_json({'ok': True, 'via': 'beefweb', 'command': cmd})
            return
        except Exception:
            pass
        exe = find_foobar()
        if not exe:
            self._send_json({'ok': False, 'error': '没找到 foobar2000（Beefweb 也没连上）'})
            return
        # 没在运行就别用命令行把 foobar2000 拉起来，否则切歌会连带弹出它的主窗口
        if not find_foobar_window():
            self._send_json({'ok': False, 'running': False,
                             'error': 'foobar2000 没在运行，先在面板里点「启动 foobar2000」'})
            return
        try:
            subprocess.Popen([exe, '/' + cmd], stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, shell=False)
        except OSError as exc:
            self._send_json({'ok': False, 'error': str(exc)}, 500)
            return
        self._send_json({'ok': True, 'via': 'exe', 'command': cmd})

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header('Content-Length', '0')
        self._cors()
        self.end_headers()

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path.rstrip('/') or '/'
        if route == '/foobar/start':
            self._send_foobar_start()
            return
        if route == '/foobar/show':
            self._send_foobar_show()
            return
        if route == '/foobar/hide':
            self._send_foobar_hide()
            return
        if route == '/foobar/pause-hide':
            self._send_foobar_pause_hide()
            return
        self._send_json({'ok': False, 'error': '未知接口: ' + route}, 404)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        route = parsed.path.rstrip('/') or '/'
        query = urllib.parse.parse_qs(parsed.query)

        if route == '/status':
            self._send_json({'ok': True, 'service': 'music', 'port': PORT})
            return

        if route == '/browse':
            self._send_browse((query.get('dir') or [''])[0])
            return

        if route == '/media':
            self._send_media((query.get('path') or [''])[0])
            return

        if route == '/cover':
            self._send_cover((query.get('path') or [''])[0])
            return

        if route == '/foobar/state':
            self._send_foobar_state()
            return

        if route == '/foobar':
            self._send_foobar((query.get('c') or [''])[0])
            return

        self._send_json({'ok': False, 'error': '未知接口: ' + route}, 404)


def main():
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.daemon_threads = True
    print('music bridge on http://%s:%d' % (HOST, PORT), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == '__main__':
    main()
