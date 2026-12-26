# Token 消耗与余额面板 · 源代码提取

- 来源文件：frontend/index.html（单文件前端，样式、结构、脚本都在这一个文件里）
- 模块定位：主窗口左侧栏（aside#chatListPanel）底部常驻的卡片面板；左侧栏不可见时，退回输入条左下角的余额角标 balanceChip 兜底
- 使用说明：下面每个代码块都是从当前 frontend/index.html 原样摘出的（未做任何改动），标题里的行号就是提取时在文件中的行号

## 一、样式：左侧栏里的卡片面板 .token-panel（第 4121–4138 行）

```html
        /* 嵌在左侧栏底部的 Token 消耗与余额面板（在主窗口内部，随侧栏宽度自适应） */
        .token-panel {
            flex: 0 0 auto;
            position: relative;
            margin: 0 8px 10px;
            padding: 10px 10px 8px;
            border-radius: 12px;
            background: var(--t-surf-f2f3f7);
            border: 1px solid var(--line);
            box-shadow: 0 1px 4px rgba(0, 0, 0, .06);
            min-width: 0;
        }
        .token-panel[hidden] { display: none; }
        .token-panel .context-pop-title { margin-bottom: 7px; font-size: 11.5px; }
        .ctx-reset-btn { white-space: nowrap; padding: 1px 6px; font-size: 9.5px; }
        .token-panel .ctx-stat-row { font-size: 11px; }
        .token-panel .ctx-stat-row b { font-size: 12px; }
        .token-panel .ctx-balance-tip { margin: 6px 0 0; font-size: 10px; color: var(--ink-3); line-height: 1.4; }
```

## 二、结构：放进 aside#chatListPanel 里的面板 DOM（第 6295–6306 行）

```html
                <!-- Token 消耗与余额面板：直接嵌在左侧栏底部，随主窗口一起收放，不再浮在窗口外 -->
                <div class="token-panel" id="tokenPanel" hidden>
                    <div class="context-pop-title">Token 消耗与余额<button type="button" class="ctx-reset-btn" id="ctxTokenReset" title="清零本地统计（不影响接口余额）">清零</button></div>
                    <div class="ctx-stat-row"><span>累计消耗</span><b id="ctxTokenGlobal">0</b><i>全部对话</i></div>
                    <div class="ctx-stat-row"><span>当前对话</span><b id="ctxTokenConv">0</b><i id="ctxTokenConvName"></i></div>
                    <div class="ctx-stat-row" id="ctxLastRound" hidden><span>最近一轮</span><b id="ctxLastRoundText">—</b><i id="ctxLastRoundNote"></i></div>
                    <div class="ctx-stat-row ctx-balance-row">
                        <span>接口余额</span><b id="ctxBalance">—</b>
                        <button type="button" class="ctx-balance-refresh" id="ctxBalanceRefresh" title="重新查询余额">刷新</button>
                    </div>
                    <p class="ctx-balance-tip" id="ctxBalanceTip">打开时自动查询一次（DeepSeek 风格接口支持，其它接口可能不支持）</p>
                </div>
```

## 三、脚本：定位与显隐 positionContextUsage()（第 14168–14205 行）

```html
    function positionContextUsage() {
        const el = document.getElementById('contextUsage');
        const form = document.getElementById('chatForm');
        if (!el || !form) return;
        // 工作对话用 chatForm 定位；看板娘形态下它被藏起来（量不到尺寸），退回 petForm
        const petForm = document.getElementById('petForm');
        const ref = form.getBoundingClientRect().width > 0 ? form : petForm;
        const r = ref.getBoundingClientRect();
        el.style.right = Math.max(8, Math.round(window.innerWidth - r.right + 14)) + 'px';
        el.style.bottom = Math.max(8, Math.round(window.innerHeight - r.top + 10)) + 'px';
        const chip = document.getElementById('balanceChip');
        const panel = document.getElementById('tokenPanel');
        // Token 消耗与余额整个模块常驻左侧列表栏的左下角；看板娘形态（列表栏隐藏）退回小角标跟随输入条
        const list = document.getElementById('chatListPanel');
        const lr = list && !list.hidden ? list.getBoundingClientRect() : null;
        if (panel) {
            // 面板已经是左侧栏里的普通子元素，只控制显隐；位置与宽度由侧栏布局自动决定
            if (lr && lr.width > 0) {
                panel.hidden = false;
                panel.style.left = '';
                panel.style.width = '';
                panel.style.bottom = '';
                if (chip) chip.hidden = true;
            } else {
                panel.hidden = true;
            }
        }
        if (chip) {
            if (!panel || panel.hidden) {
                chip.hidden = false;
                chip.style.left = Math.max(8, Math.round(r.left + 14)) + 'px';
                chip.style.bottom = Math.max(8, Math.round(window.innerHeight - r.top + 10)) + 'px';
            } else {
                chip.hidden = true;
            }
        }
        positionContextPopover();
    }
```

## 四、脚本：查余额时点亮角标兜底（第 14347–14353 行）

```html
        // 只有面板不在场（看板娘形态）才亮出小角标；工作模式由 tokenPanel 承担
        const chip = document.getElementById('balanceChip');
        const panel = document.getElementById('tokenPanel');
        if (chip && (!panel || panel.hidden)) {
            chip.hidden = false;
            chip.classList.add('refreshing');
        }
```

## 五、脚本：余额渲染后同步角标（第 14401–14411 行）

```html
        // 左下角角标同步（面板在场时角标保持隐藏）
        const panelNow = document.getElementById('tokenPanel');
        if (chip && (!panelNow || panelNow.hidden)) {
            chip.hidden = false;
            if (chipText) chipText.textContent = text;
            chip.title = list.length
                ? '接口余额' + (data.isAvailable ? '' : '（⚠️ 已不可用）') + ' · 查询于 '
                    + new Date(balanceCacheAt).toLocaleTimeString() + '，点击刷新'
                : '接口没返回余额信息，点击重试';
        }
    }
```

## 六、脚本：事件绑定（第 14471–14483 行）

```html
        document.getElementById('ctxBalanceRefresh').addEventListener('click', () => fetchBalance(true));
        document.getElementById('ctxTokenReset').addEventListener('click', () => {
            if (!confirm('清零本地 Token 消耗统计？（只清这里的数字，不影响接口余额，接口该扣的已经扣了）')) return;
            tokenStats = { global: 0, convs: {} };
            try { localStorage.setItem(TOKEN_STATS_KEY, JSON.stringify(tokenStats)); } catch (e) { /* 存满就算了 */ }
            lastRoundUsage = null;
            renderTokenStats();
            renderLastRound();
        });
        // 左下角余额角标：点击刷新；页面加载就拉一次，角标常驻显示
        const balanceChip = document.getElementById('balanceChip');
        if (balanceChip) balanceChip.addEventListener('click', () => fetchBalance(true));
        fetchBalance(false);
```

## 七、要点

1. 位置：面板是 aside#chatListPanel（.chat-list，flex-direction: column）里的最后一个子元素，跟在「对话 / 文件」两个页签之后，靠 flex 布局贴底；不再是 position: fixed 的浮动层
2. 显隐：positionContextUsage() 只看左侧栏的实际宽度（lr.width > 0）——有宽度就显示面板并隐藏 balanceChip，没宽度就反过来，让角标跟着输入条走
3. 宽度：flex: 0 0 auto + margin: 0 8px 10px，宽度由侧栏决定，拖分隔条 .chat-splitter 时自动跟随；面板里再写死 left / width / bottom 的旧逻辑已经清掉
4. 窄窗口兜底：样式表里 .chat-list 在窄窗口下是 display: none，面板会跟着隐藏，此时由 balanceChip 接棒显示余额
5. 数据：消耗按接口返回的真实 usage 累计，存 localStorage 的 qingyue.tokenStats；余额查后端 /ai/config/balance（DeepSeek 风格的 /user/balance），缓存 60 秒，「刷新」强制重查
