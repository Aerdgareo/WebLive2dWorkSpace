/**
 * frontend/verify.js —— 前端改动的一键验证防线
 *
 * 背景：index.html 是两万多行的单文件，历史上有 AI 用行号补丁改坏过它
 * （函数被覆盖、引用未定义变量，语法检查全绿但页面全崩）。
 * 纯 node --check 抓不到运行时错误，所以本脚本做四层检查：
 *
 *   1. 语法校验：抽全部内联 <script> 段跑 node --check
 *   2. 未定义标识符粗扫：函数体里调用但全文件没定义的名字
 *   3. 真跑页面：内置静态服务器 + headless Chrome，抓未捕获异常
 *   4. DOM 冒烟：看板娘等动态节点必须真的挂上（证明初始化链没中断）
 *
 * 用法：node frontend/verify.js   （退出码 0 = 全绿，1 = 有问题）
 * 改完 frontend/index.html 必须先跑这个再交付。
 */
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const http = require('http');
const { execFileSync, spawn } = require('child_process');

const ROOT = path.join(__dirname, '..');
const FRONTEND = path.join(ROOT, 'frontend');
const HTML_PATH = path.join(FRONTEND, 'index.html');
const TMP = fs.mkdtempSync(path.join(os.tmpdir(), 'qy-verify-'));

let failed = 0;
const ok = (msg) => console.log('  ✅ ' + msg);
const bad = (msg) => { failed++; console.log('  ❌ ' + msg); };

/** 从 html 里抽出所有内联 script 段（跳过外链） */
function inlineScripts(html) {
    const out = [];
    const re = /<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi;
    let m;
    while ((m = re.exec(html))) {
        if (m[1].trim()) out.push(m[1]);
    }
    return out;
}

/** 按花括号配对截取一个完整函数源码 */
function extractFn(code, name) {
    const at = code.search(new RegExp('function ' + name + '\\s*\\('));
    if (at < 0) return null;
    let i = code.indexOf('{', at), depth = 0, end = -1;
    for (; i < code.length; i++) {
        if (code[i] === '{') depth++;
        else if (code[i] === '}') { depth--; if (!depth) { end = i + 1; break; } }
    }
    return end > 0 ? code.slice(at, end) : null;
}

/* ---------------- 1. 语法校验 ---------------- */
function checkSyntax(html) {
    console.log('\n[1/4] 内联脚本语法校验（node --check）');
    const scripts = inlineScripts(html);
    scripts.forEach((code, idx) => {
        const file = path.join(TMP, 'inline_' + (idx + 1) + '.js');
        fs.writeFileSync(file, code, 'utf8');
        try {
            execFileSync(process.execPath, ['--check', file], { stdio: 'pipe' });
            ok('script#' + (idx + 1) + '（' + code.split('\n').length + ' 行）');
        } catch (e) {
            bad('script#' + (idx + 1) + ' 语法错误：\n' + String(e.stderr || e.message).split('\n').slice(0, 8).join('\n'));
        }
    });
}

/* ---------------- 2. 未定义标识符粗扫 ---------------- */
function collectExternalDefs(html) {
    // 外链脚本（live2d 插件、cubism 核心、Artplayer 等）提供的全局符号也算「已定义」
    const defs = new Set();
    const srcRe = /<script\s+src="([^"]+)"/gi;
    let m;
    while ((m = srcRe.exec(html))) {
        const file = path.join(FRONTEND, decodeURIComponent(m[1].split('?')[0]));
        let code = '';
        try { code = fs.readFileSync(file, 'utf8'); } catch (e) { continue; }
        const defRe = /(?:function|class)\s+([A-Za-z_$][\w$]*)/g;
        while ((m = defRe.exec(code))) defs.add(m[1]);
        // 全局导出：window.xxx = / var xxx = / const xxx =（min 代码里也抓，消掉短名误报）
        const wRe = /window\.([A-Za-z_$][\w$]*)\s*=/g;
        while ((m = wRe.exec(code))) defs.add(m[1]);
        const vRe = /(?:^|[;\n{(,])\s*(?:var|const|let|function)\s+([A-Za-z_$][\w$]*)/g;
        while ((m = vRe.exec(code))) defs.add(m[1]);
    }
    return defs;
}

function checkUndefinedNames(html) {
    console.log('\n[2/4] 未定义标识符粗扫');
    const scripts = inlineScripts(html);
    let code = scripts.join('\n;\n');

    // 清掉字符串字面量与模板串的内容：CSS 里的 rgba( / calc( / translate( 都是伪调用
    code = code
        .replace(/'(?:[^'\\\n]|\\.)*'/g, "''")
        .replace(/"(?:[^"\\\n]|\\.)*"/g, '""')
        .replace(/`(?:[^`\\]|\\.)*`/g, '``');

    const defs = new Set([...collectExternalDefs(html)]);
    let m;
    const defRe = /(?:async\s+)?function\s+([A-Za-z_$][\w$]*)/g;
    while ((m = defRe.exec(code))) defs.add(m[1]);
    const varRe = /(?:const|let|var)\s+([A-Za-z_$][\w$]*)/g;
    while ((m = varRe.exec(code))) defs.add(m[1]);
    // window/document 上挂过的全局属性也算定义（如 window.__qingyueDragReady）
    const globalRe = /window\.([A-Za-z_$][\w$]*)\s*=/g;
    while ((m = globalRe.exec(code))) defs.add(m[1]);
    // 对象/类方法简写：acceptNode(name) { / onClick() { 等
    const methodRe = /(?:^|[;,\n{(])\s*([A-Za-z_$][\w$]*)\s*\(([\w$,\s]*)\)\s*\{/gm;
    while ((m = methodRe.exec(code))) {
        defs.add(m[1]);
        m[2].split(',').forEach(p => { const t = p.trim(); if (t) defs.add(t); });
    }
    // 箭头函数与 function 形参（Promise 的 resolve / reject 等）
    const paramRe = /\(([\w$,\s]+)\)\s*=>|function\s*[\w$]*\s*\(([\w$,\s]*)\)/g;
    while ((m = paramRe.exec(code))) {
        (m[1] || m[2] || '').split(',').forEach(p => { const t = p.trim(); if (t) defs.add(t); });
    }
    // 外链 cubism / live2d 运行时暴露但定义形式抓不到的接口
    const externalApi = new Set(['startMotion', 'startRandomMotion', 'setExpression',
        'setRandomExpression', 'stopAllMotions', 'setParameterValueById', 'getParameterIndex',
        'getParameterValueById', 'getMotionCount', 'getMotionGroupCount', 'getMotionGroupName',
        'getExpressionCount', 'getExpressionName', 'isFinished', 'getLive2DManager',
        'getCanvasWidth', 'getCanvasHeight', 'getModel', 'getModelMatrix', 'initWidget',
        'isTypeSupported', 'getUserMedia']);
    externalApi.forEach(n => defs.add(n));
    // 已知误报：正则字面量内容没法和除法区分。「H」来自字幕颜色正则 /\\1?c&H(..)&?/，
    // 「an」来自字幕对齐正则 /\\an(\d)/（都在 mpv 字幕解析那一段）
    const knownNoise = new Set(['H', 'an']);
    knownNoise.forEach(n => defs.add(n));

    const builtin = new Set(['if', 'for', 'while', 'switch', 'catch', 'function', 'return', 'typeof',
        'new', 'await', 'async', 'in', 'of', 'do', 'else', 'try', 'throw', 'void', 'delete',
        'JSON', 'Math', 'Object', 'Array', 'String', 'Number', 'Boolean', 'Set', 'Map', 'WeakMap',
        'Promise', 'Symbol', 'Date', 'RegExp', 'Error', 'TypeError', 'RangeError', 'SyntaxError',
        'document', 'window', 'localStorage', 'sessionStorage', 'navigator', 'location', 'history',
        'console', 'alert', 'confirm', 'prompt', 'fetch', 'WebSocket', 'AbortController',
        'setTimeout', 'setInterval', 'clearTimeout', 'clearInterval', 'requestAnimationFrame',
        'cancelAnimationFrame', 'parseInt', 'parseFloat', 'isNaN', 'isFinite', 'encodeURIComponent',
        'decodeURIComponent', 'encodeURI', 'decodeURI', 'structuredClone', 'queueMicrotask',
        'ResizeObserver', 'MutationObserver', 'IntersectionObserver', 'PerformanceObserver',
        'CustomEvent', 'Event', 'PointerEvent', 'MouseEvent', 'KeyboardEvent', 'URL', 'URLSearchParams',
        'Blob', 'File', 'FileReader', 'FormData', 'Image', 'Audio', 'CanvasRenderingContext2D',
        'DOMParser', 'XMLHttpRequest', 'Notification', 'Intl', 'Reflect', 'Proxy', 'Infinity', 'NaN',
        'undefined', 'null', 'true', 'false', 'this', 'super', 'arguments', 'globalThis',
        'getComputedStyle', 'matchMedia', 'scrollTo', 'getSelection', 'createObjectURL',
        'revokeObjectURL', 'btoa', 'atob', 'crypto']);
    // 任何元素上都会出现的方法 / 样式词等已知误报
    const noise = new Set(['closest', 'querySelector', 'querySelectorAll', 'getElementById',
        'addEventListener', 'removeEventListener', 'setAttribute', 'getAttribute', 'hasAttribute',
        'removeAttribute', 'appendChild', 'removeChild', 'insertBefore', 'replaceChild', 'append',
        'prepend', 'remove', 'cloneNode', 'contains', 'compareDocumentPosition', 'trim', 'trimStart',
        'trimEnd', 'split', 'slice', 'splice', 'map', 'filter', 'forEach', 'some', 'every', 'find',
        'findIndex', 'findLast', 'reduce', 'join', 'concat', 'includes', 'indexOf', 'lastIndexOf',
        'startsWith', 'endsWith', 'replace', 'replaceAll', 'match', 'matchAll', 'padStart', 'padEnd',
        'repeat', 'charAt', 'charCodeAt', 'codePointAt', 'at', 'fromCharCode', 'fromCodePoint',
        'toUpperCase', 'toLowerCase', 'toLocaleUpperCase', 'toLocaleLowerCase', 'normalize',
        'keys', 'values', 'entries', 'assign', 'freeze', 'from', 'of', 'isArray', 'stringify',
        'parse', 'round', 'floor', 'ceil', 'abs', 'max', 'min', 'trunc', 'sign', 'pow', 'sqrt',
        'random', 'hypot', 'log', 'log2', 'sin', 'cos', 'tan', 'atan', 'atan2', 'cbrt', 'now',
        'getFullYear', 'getMonth', 'getDate', 'getHours', 'getMinutes', 'getSeconds',
        'string', 'number', 'boolean', 'rgba', 'hsla', 'calc', 'var', 'gradient', 'blur',
        'saturate', 'brightness', 'translate', 'translateX', 'translateY', 'translate3d',
        'rotate', 'rotateX', 'rotateY', 'scale', 'scaleX', 'scaleY', 'skew', 'matrix', 'steps',
        'cubicBezier', 'bezier', 'attr', 'path', 'url', 'media', 'supports', 'not', 'and', 'or',
        'rect', 'circle', 'linear', 'stop', 'drop', 'invert', 'opacity', 'contrast', 'sepia',
        'hueRotate', 'createRange', 'createTreeWalker', 'createDocumentFragment', 'createElement',
        'createTextNode', 'createComment', 'createEvent', 'elementFromPoint', 'elementsFromPoint',
        'execCommand', 'open', 'close', 'postMessage', 'focus', 'blur', 'click', 'submit', 'reset',
        'select', 'getBoundingClientRect', 'getClientRects', 'insertAdjacentHTML',
        'insertAdjacentElement', 'scrollIntoView', 'scrollBy', 'requestFullscreen', 'exitFullscreen',
        'setPointerCapture', 'releasePointerCapture', 'hasPointerCapture', 'showModal', 'preventDefault',
        'stopPropagation', 'stopImmediatePropagation', 'createObjectURL', 'revokeObjectURL',
        'test', 'exec', 'compile', 'toString', 'valueOf', 'toLocaleString', 'bind', 'call', 'apply',
        'next', 'nextNode', 'previousNode', 'firstChild', 'acceptNode', 'observe', 'unobserve',
        'disconnect', 'takeRecords', 'has', 'set', 'get', 'delete', 'clear', 'add', 'then', 'catch',
        'finally', 'resolve', 'reject', 'all', 'allSettled', 'any', 'race', 'platform', 'env',
        'Bash', 'http', 'https', 'ws']);

    const missing = new Set();
    // 只抓「裸调用」：负向后行断言排除 .method( / ?.method( / 对象属性链上的调用，
    // new Foo( 也在后面单独排除
    const callRe = /(?<![\w$.\]])([A-Za-z_$][\w$]*)\s*\(/g;
    const callText = code;
    while ((m = callRe.exec(callText))) {
        const n = m[1];
        if (defs.has(n) || builtin.has(n)) continue;
        // 排除 new Foo( ：看候选名前面 4 个字符是不是 'new '
        const before = callText.slice(Math.max(0, m.index - 4), m.index);
        if (before === 'new ') continue;
        missing.add(n);
    }
    if (missing.size) {
        bad('以下名字被调用但未定义（请人工确认）：' + [...missing].join(', '));
    } else {
        ok('没有发现未定义就被调用的标识符');
    }
}

/* ---------------- 极简静态服务器 ---------------- */
const MIME = {
    '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
    '.mjs': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg',
    '.png': 'image/png', '.gif': 'image/gif', '.svg': 'image/svg+xml', '.webp': 'image/webp',
    '.ico': 'image/x-icon', '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf',
    '.mp3': 'audio/mpeg', '.ogg': 'audio/ogg', '.wav': 'audio/wav', '.map': 'application/json'
};

function startServer(port) {
    return new Promise((resolve, reject) => {
        const server = http.createServer((req, res) => {
            const urlPath = decodeURIComponent((req.url || '/').split('?')[0]);
            const file = path.normalize(path.join(FRONTEND, urlPath === '/' ? 'index.html' : urlPath));
            if (!file.startsWith(FRONTEND)) { res.writeHead(403); res.end(); return; }
            fs.readFile(file, (err, data) => {
                if (err) { res.writeHead(404); res.end('not found'); return; }
                res.writeHead(200, { 'Content-Type': MIME[path.extname(file).toLowerCase()] || 'application/octet-stream' });
                res.end(data);
            });
        });
        server.on('error', reject);
        server.listen(port, '127.0.0.1', () => resolve(server));
    });
}

/** 找一个能用的 Chromium 内核浏览器 */
function findBrowser() {
    const candidates = [
        'C:/Program Files/Google/Chrome/Application/chrome.exe',
        'C:/Program Files (x86)/Google/Chrome/Application/chrome.exe',
        'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',
        'C:/Program Files/Microsoft/Edge/Application/msedge.exe'
    ];
    for (const c of candidates) {
        if (fs.existsSync(c)) return c;
    }
    return null;
}

/* ---------------- 3+4. 真跑页面 + DOM 冒烟 ---------------- */
function runPage(browser) {
    return new Promise((resolve, reject) => {
        const args = ['--headless=new', '--disable-gpu', '--user-data-dir=' + path.join(TMP, 'profile'),
            '--enable-logging=stderr', '--v=0', '--virtual-time-budget=12000',
            '--dump-dom', 'http://127.0.0.1:8899/index.html'];
        const child = spawn(browser, args, { stdio: ['ignore', 'pipe', 'pipe'] });
        let stdout = '', stderr = '';
        const timer = setTimeout(() => { child.kill(); reject(new Error('浏览器 30 秒没有退出')); }, 30000);
        child.stdout.on('data', d => { stdout += d; });
        child.stderr.on('data', d => { stderr += d; });
        child.on('close', () => { clearTimeout(timer); resolve({ stdout, stderr }); });
        child.on('error', err => { clearTimeout(timer); reject(err); });
    });
}

function checkRuntime(stderr, dom) {
    console.log('\n[3/4] 页面运行时检查（headless Chrome）');
    // 只看 console 里的未捕获异常 / error 级输出；网络 404、后端没启动的连接拒绝不算 JS 错误
    const lines = stderr.split('\n').filter(l => l.includes('INFO:CONSOLE'));
    const errors = lines.filter(l => /uncaught|referenceerror|typeerror|syntaxerror/i.test(l));
    if (errors.length) {
        bad('页面有未捕获异常：');
        errors.slice(0, 5).forEach(l => console.log('      ' + l.trim().slice(0, 220)));
    } else {
        ok('无未捕获异常');
    }

    console.log('\n[4/4] DOM 冒烟（动态挂载证明初始化链跑通）');
    // #waifu 是 live2d 插件动态建的：它在 = 从头到尾的顶层脚本都没被中断
    if (dom.includes('id="waifu"') && dom.includes('waifu-active')) {
        ok('看板娘已挂载（#waifu.waifu-active）');
    } else {
        bad('看板娘没有挂载——初始化链很可能中断在它之前');
    }
    if (dom.includes('id="musicPanel"')) {
        ok('音乐面板存在');
    } else {
        bad('音乐面板缺失');
    }
}

/* ---------------- 主流程 ---------------- */
(async () => {
    console.log('== 前端验证防线 ==  ' + new Date().toLocaleString());
    const html = fs.readFileSync(HTML_PATH, 'utf8');

    checkSyntax(html);
    checkUndefinedNames(html);

    const browser = findBrowser();
    if (!browser) {
        console.log('\n[3/4][4/4] 跳过：本机没找到 Chrome / Edge');
    } else {
        let server = null;
        try {
            server = await startServer(8899);
            const { stdout, stderr } = await runPage(browser);
            checkRuntime(stderr, stdout);
        } catch (e) {
            bad('页面跑不起来：' + e.message);
        } finally {
            if (server) server.close();
        }
    }

    console.log('\n== 结果：' + (failed ? failed + ' 项问题' : '全部通过') + ' ==');
    try { fs.rmSync(TMP, { recursive: true, force: true }); } catch (e) { /* 临时目录删不掉就算了 */ }
    process.exit(failed ? 1 : 0);
})();