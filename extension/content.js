/**
 * 清月 · 网页看板娘 —— 页面脚本
 * 在任意网页右下角挂一个浮窗，浮窗里用 iframe 装本机的清月页面（?embed=pet）：
 * 模型、台词气泡、聊天输入、语音、换模型工具都在里面。
 *
 * 约定：
 *  - 清月自己的页面（/viewer/index.html）不重复注入；
 *  - 浮窗可拖动（标题条）、可收起成小圆球、可关掉，位置记在扩展存储里；
 *  - 没启动后端、或被网页 CSP 挡住 iframe 时，浮窗里给出提示和重试按钮。
 */

const PET_PAGE = /^\/viewer\//;
const STORE_ENABLED = 'qyEnabled';
const STORE_POS = 'qyPosition';
const FRAME_WIDTH = 420;
const FRAME_HEIGHT = 620;

function isPetPage() {
    try {
        const u = new URL(location.href);
        return (u.hostname === '127.0.0.1' || u.hostname === 'localhost') && PET_PAGE.test(u.pathname);
    } catch (err) {
        return false;
    }
}

function canUseExtensionAPI() {
    try {
        return !!(chrome && chrome.runtime && chrome.runtime.id && chrome.storage);
    } catch (err) {
        return false;
    }
}

if (!isPetPage() && canUseExtensionAPI()) {
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot, { once: true });
    } else {
        boot();
    }
}

async function boot() {
    let cfg;
    try {
        cfg = await chrome.storage.local.get({ [STORE_ENABLED]: true, [STORE_POS]: null });
    } catch (err) {
        // 扩展刚更新完、上下文还没热起来，等下次页面加载
        return;
    }
    if (cfg[STORE_ENABLED]) createWidget(cfg[STORE_POS]);

    try {
        chrome.storage.onChanged.addListener((changes, area) => {
            if (area !== 'local' || !(STORE_ENABLED in changes)) return;
            if (changes[STORE_ENABLED].newValue) createWidget();
            else removeWidget();
        });
    } catch (err) {
        // 忽略
    }

    try {
        chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
            if (!msg || (msg.type !== 'qy:toggle-here' && msg.type !== 'qy:visible')) return;
            if (msg.type === 'qy:visible') {
                sendResponse({ visible: !!document.getElementById('qingyue-pet-host') });
                return;
            }
            if (document.getElementById('qingyue-pet-host')) {
                removeWidget();
                sendResponse({ visible: false });
            } else {
                createWidget();
                sendResponse({ visible: true });
            }
        });
    } catch (err) {
        // 忽略
    }
}

let widget = null;

function removeWidget() {
    if (widget && widget.host && widget.host.parentNode) widget.host.parentNode.removeChild(widget.host);
    widget = null;
}

function createWidget(savedPos) {
    if (document.getElementById('qingyue-pet-host')) return;

    const host = document.createElement('div');
    host.id = 'qingyue-pet-host';
    host.style.cssText = 'position:fixed;z-index:2147483000;right:18px;bottom:18px;';
    const shadow = host.attachShadow({ mode: 'open' });
    shadow.innerHTML = `
        <style>
            :host { all: initial; }
            * { box-sizing: border-box; }
            .qy-wrap {
                width: ${FRAME_WIDTH}px;
                height: ${FRAME_HEIGHT}px;
                display: flex;
                flex-direction: column;
                border-radius: 18px;
                overflow: hidden;
                box-shadow: 0 24px 60px -20px rgba(20, 22, 32, .5);
                background: transparent;
                font-family: system-ui, -apple-system, "Microsoft YaHei", sans-serif;
            }
            .qy-bar {
                flex: 0 0 30px;
                display: flex;
                align-items: center;
                gap: 6px;
                padding: 0 8px;
                background: rgba(24, 26, 36, .84);
                color: #fff;
                font-size: 12px;
                cursor: grab;
                user-select: none;
                backdrop-filter: blur(8px);
            }
            .qy-bar:active { cursor: grabbing; }
            .qy-dot { width: 7px; height: 7px; border-radius: 50%; background: #7ee0a1; }
            .qy-title { flex: 1; letter-spacing: .5px; }
            .qy-btn {
                width: 20px;
                height: 20px;
                display: grid;
                place-items: center;
                padding: 0;
                border: 0;
                border-radius: 6px;
                background: transparent;
                color: #fff;
                font-size: 13px;
                line-height: 1;
                cursor: pointer;
                opacity: .8;
            }
            .qy-btn:hover { background: rgba(255, 255, 255, .16); opacity: 1; }
            .qy-body { position: relative; flex: 1; min-height: 0; background: transparent; }
            .qy-iframe { width: 100%; height: 100%; display: block; border: 0; background: transparent; }
            .qy-tip {
                position: absolute;
                inset: 0;
                display: flex;
                flex-direction: column;
                align-items: center;
                justify-content: center;
                gap: 10px;
                padding: 18px;
                text-align: center;
                font-size: 12.5px;
                line-height: 1.7;
                color: #3d4152;
                background: rgba(255, 255, 255, .94);
                backdrop-filter: blur(10px);
            }
            .qy-tip[hidden] { display: none; }
            .qy-tip strong { font-size: 13.5px; color: #23252f; }
            .qy-tip button {
                padding: 6px 14px;
                border: 1px solid rgba(201, 69, 95, .35);
                border-radius: 999px;
                background: rgba(201, 69, 95, .1);
                color: #a92f49;
                font-size: 12.5px;
                cursor: pointer;
            }
            .qy-tip button:hover { background: rgba(201, 69, 95, .18); }
            .qy-tip a { color: #a92f49; }
            .qy-ball {
                position: fixed;
                right: 18px;
                bottom: 18px;
                width: 52px;
                height: 52px;
                display: none;
                place-items: center;
                border-radius: 50%;
                border: 0;
                background: linear-gradient(150deg, #d95a72, #b93352);
                color: #fff;
                font-size: 18px;
                font-weight: 700;
                box-shadow: 0 14px 30px -12px rgba(150, 30, 60, .8);
                cursor: pointer;
            }
            .qy-ball[data-show="1"] { display: grid; }
        </style>
        <div class="qy-wrap">
            <div class="qy-bar" data-role="bar">
                <span class="qy-dot"></span>
                <span class="qy-title">清月</span>
                <button class="qy-btn" data-act="reload" title="重新连接清月">⟳</button>
                <button class="qy-btn" data-act="collapse" title="收起">—</button>
                <button class="qy-btn" data-act="close" title="在这个网页关掉">✕</button>
            </div>
            <div class="qy-body">
                <iframe class="qy-iframe" title="清月看板娘" allow="microphone; autoplay; clipboard-read; clipboard-write"></iframe>
                <div class="qy-tip" data-role="loading" hidden>
                    <strong>清月正在赶来…</strong>
                    <span>第一次加载模型会慢一点点</span>
                </div>
                <div class="qy-tip" data-role="error" hidden>
                    <strong data-role="error-title">没连上清月</strong>
                    <span data-role="error-text"></span>
                    <button type="button" data-act="retry">重试</button>
                </div>
            </div>
        </div>
        <button class="qy-ball" type="button" title="叫回清月">清</button>
    `;

    const wrap = shadow.querySelector('.qy-wrap');
    const bar = shadow.querySelector('[data-role="bar"]');
    const iframe = shadow.querySelector('.qy-iframe');
    const loading = shadow.querySelector('[data-role="loading"]');
    const errorBox = shadow.querySelector('[data-role="error"]');
    const errorTitle = shadow.querySelector('[data-role="error-title"]');
    const errorText = shadow.querySelector('[data-role="error-text"]');
    const ball = shadow.querySelector('.qy-ball');

    let readyTimer = 0;
    let baseUrl = '';

    widget = { host, iframe, ready: false };

    /** 浮窗尺寸按视口收一收，小屏上别顶到边 */
    function layout() {
        const width = Math.round(Math.min(FRAME_WIDTH, window.innerWidth - 24));
        const height = Math.round(Math.min(FRAME_HEIGHT, window.innerHeight - 24));
        wrap.style.width = Math.max(220, width) + 'px';
        wrap.style.height = Math.max(260, height) + 'px';
    }

    function applySavedPosition(pos) {
        if (!pos || !isFinite(pos.left) || !isFinite(pos.top)) return;
        const left = Math.min(Math.max(0, pos.left), Math.max(0, window.innerWidth - 80));
        const top = Math.min(Math.max(0, pos.top), Math.max(0, window.innerHeight - 80));
        host.style.left = left + 'px';
        host.style.top = top + 'px';
        host.style.right = 'auto';
        host.style.bottom = 'auto';
    }

    function showLoading() {
        loading.hidden = false;
        errorBox.hidden = true;
    }

    function showError(title, text) {
        loading.hidden = true;
        errorBox.hidden = false;
        errorTitle.textContent = title;
        errorText.textContent = text;
    }

    function markReady() {
        if (!widget || widget.ready) return;
        widget.ready = true;
        clearTimeout(readyTimer);
        loading.hidden = true;
        errorBox.hidden = true;
    }

    async function load(forceProbe) {
        showLoading();
        try {
            const res = await chrome.runtime.sendMessage({ type: 'qy:base', force: !!forceProbe });
            baseUrl = res && res.base ? res.base : '';
        } catch (err) {
            baseUrl = '';
        }
        if (!baseUrl) {
            showError('清月没启动', '先在项目目录运行「启动.bat」，看到 8081 起来后再点重试。');
            return;
        }
        iframe.src = baseUrl + '/viewer/index.html?embed=pet';
        // 页面里的 handshake 会提前收工；这里只是兜底：CSP 挡掉 iframe 时不会有人来握手
        clearTimeout(readyTimer);
        readyTimer = setTimeout(() => {
            if (!widget || widget.ready) return;
            showError('这个网页挡住了浮窗', '网页的 CSP 不允许内嵌本地页面。换一个网页试试，或在清月自己的页面里聊天。');
        }, 9000);
    }

    function collapse(toBall) {
        if (toBall) {
            wrap.style.display = 'none';
            ball.dataset.show = '1';
        } else {
            wrap.style.display = 'flex';
            ball.dataset.show = '0';
        }
    }

    bar.addEventListener('click', event => {
        const btn = event.target.closest('[data-act]');
        if (!btn) return;
        const act = btn.dataset.act;
        if (act === 'reload') load(true);
        else if (act === 'collapse') collapse(true);
        else if (act === 'close') removeWidget();
    });

    errorBox.addEventListener('click', event => {
        const btn = event.target.closest('[data-act="retry"]');
        if (btn) load(true);
    });

    ball.addEventListener('click', () => collapse(false));

    // 标题条拖动整个浮窗
    bar.addEventListener('pointerdown', event => {
        if (event.button !== 0 || event.target.closest('[data-act]')) return;
        const start = {
            x: event.clientX,
            y: event.clientY,
            left: host.getBoundingClientRect().left,
            top: host.getBoundingClientRect().top
        };
        const onMove = move => {
            const left = Math.min(Math.max(0, start.left + move.clientX - start.x), window.innerWidth - 60);
            const top = Math.min(Math.max(0, start.top + move.clientY - start.y), window.innerHeight - 60);
            host.style.left = left + 'px';
            host.style.top = top + 'px';
            host.style.right = 'auto';
            host.style.bottom = 'auto';
        };
        const onUp = () => {
            document.removeEventListener('pointermove', onMove);
            document.removeEventListener('pointerup', onUp);
            // 拖完把 iframe 的事件收回来
            iframe.style.pointerEvents = '';
            try {
                chrome.storage.local.set({
                    [STORE_POS]: { left: Math.round(parseFloat(host.style.left) || 0), top: Math.round(parseFloat(host.style.top) || 0) }
                });
            } catch (err) {
                // 存不了就下次回默认位置
            }
        };
        // 拖动时 iframe 会截走 pointermove，先让它在拖动期间不接收事件
        iframe.style.pointerEvents = 'none';
        document.addEventListener('pointermove', onMove);
        document.addEventListener('pointerup', onUp);
        event.preventDefault();
    });

    // 清月页面加载好后会 postMessage 一声，收到就收起「正在赶来」
    window.addEventListener('message', event => {
        if (!event.source || event.source !== iframe.contentWindow) return;
        const data = event.data;
        if (data && data.__qingyue === 'embed-ready') markReady();
    });

    window.addEventListener('resize', layout);

    document.documentElement.appendChild(host);
    layout();
    applySavedPosition(savedPos);
    load(false);
}
