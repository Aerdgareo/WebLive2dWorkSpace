/**
 * 清月 · 网页看板娘 —— 后台脚本
 * 只做一件事：找到本机清月后端跑在哪个端口（启动脚本会从 8080 起顺延），
 * 把可用的地址告诉页面脚本；找不到就说没启动。
 */

const PORTS = [8080, 8081, 8082, 8083, 8084, 8085, 8086, 8087, 8088];
const HOSTS = ['127.0.0.1', 'localhost'];

let cachedBase = null;

async function alive(base) {
    try {
        const res = await fetch(base + '/viewer/index.html', { method: 'HEAD', cache: 'no-store' });
        return res.ok;
    } catch (err) {
        return false;
    }
}

/** 依次试端口，命中就缓存；force=true 时重新探一遍（用户点了「重试」） */
async function probeBase(force) {
    if (cachedBase && !force) return cachedBase;
    cachedBase = null;
    for (const host of HOSTS) {
        for (const port of PORTS) {
            const base = `http://${host}:${port}`;
            if (await alive(base)) {
                cachedBase = base;
                return base;
            }
        }
    }
    return null;
}

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
    if (!msg || msg.type !== 'qy:base') return;
    probeBase(msg.force)
        .then(base => sendResponse({ base }))
        .catch(() => sendResponse({ base: null }));
    return true;
});
