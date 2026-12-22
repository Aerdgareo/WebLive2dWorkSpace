/**
 * 清月 · 网页看板娘 —— 扩展弹窗
 * 管两件事：全局「要不要在别的网页显示」，以及当前这一页临时显示 / 隐藏。
 */

const enabledEl = document.getElementById('enabled');
const toggleHereBtn = document.getElementById('toggleHere');
const statusEl = document.getElementById('status');
const openPetEl = document.getElementById('openPet');

async function init() {
    try {
        const cfg = await chrome.storage.local.get({ qyEnabled: true });
        enabledEl.checked = !!cfg.qyEnabled;
    } catch (err) {
        enabledEl.checked = true;
    }

    let base = '';
    try {
        const res = await chrome.runtime.sendMessage({ type: 'qy:base' });
        base = res && res.base ? res.base : '';
    } catch (err) {
        base = '';
    }
    statusEl.textContent = base
        ? '后端已连接：' + base
        : '没检测到后端：先在项目里运行「启动.bat」，再点一下这个弹窗里的按钮重试。';
    openPetEl.href = (base || 'http://127.0.0.1:8081') + '/viewer/index.html';

    // 看看当前这一页能不能注入（扩展商店页之类不行），顺便同步按钮文案
    try {
        const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
        if (!tab || !tab.id || !/^https?:/i.test(tab.url || '')) {
            toggleHereBtn.disabled = true;
            toggleHereBtn.textContent = '这个页面不能显示清月';
        } else {
            const here = await chrome.tabs.sendMessage(tab.id, { type: 'qy:visible' });
            if (here) toggleHereBtn.textContent = here.visible ? '在这个网页隐藏清月' : '在这个网页显示清月';
        }
    } catch (err) {
        // 页面还没注入（比如刚装扩展），刷新网页后就好
    }
}

enabledEl.addEventListener('change', async () => {
    try {
        await chrome.storage.local.set({ qyEnabled: enabledEl.checked });
    } catch (err) {
        statusEl.textContent = '保存失败，刷新扩展页后再试';
    }
});

toggleHereBtn.addEventListener('click', async () => {
    try {
        const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
        if (!tab || !tab.id) return;
        const res = await chrome.tabs.sendMessage(tab.id, { type: 'qy:toggle-here' });
        if (!res) {
            statusEl.textContent = '这一页还没注入清月，刷新一下网页再点。';
            return;
        }
        toggleHereBtn.textContent = res.visible ? '在这个网页隐藏清月' : '在这个网页显示清月';
    } catch (err) {
        statusEl.textContent = '这个网页不允许扩展注入，换一个普通网页试试。';
    }
});

init();
