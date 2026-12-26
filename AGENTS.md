# AGENTS.md —— 本项目协作规矩

面向在本仓库工作的 AI 编码助手。**先读完再动手。**

## 项目速览

- **backend/**：Spring Boot（Java 21, Maven）后端，监听 8081，**只提供 `/ai/*` 接口，不提供前端静态页**。启动用项目根目录「启动.bat」。
- **frontend/**：无构建步骤的原生前端。`index.html` 是主界面，**单个文件约 2.2 万行，其中内联脚本约 1.5 万行**；`live2d/` 下是看板娘运行时（autoload.js、waifu-tips.js）。
- **voice/**：本地 Python 桥接（语音识别 9881、mpv 视频陪伴 8091、音乐 8092）。
- 浏览器缓存靠版本号作废：改了前端就要把 `index.html` 末尾的 `autoload.js?v=N` 与 `frontend/live2d/autoload.js` 第 12 行的 `asset_version = '?v=N'` **两处一起 +1**。

## index.html 修改铁律（历史教训，不许重犯）

这个文件曾被 AI 用 PowerShell/Node 行号补丁改坏过：锚点错位覆盖了 `setupAppDrag`、引入未定义变量 `header` 导致启动链路中断，看板娘和音乐模块一起失效，而 `node --check` 语法检查全是绿的。因此：

1. **禁止按行号定位修改。** 文件行号在每次改动后都会漂移，锚点必须用带足够上下文的唯一文本匹配；替换前确认锚点在全文只命中一次。
2. **禁止一次性大段重写函数。** 用最小锚点替换做小步修改；要重写某个函数时，先读它的完整原文（引用的每个变量名都要亲眼确认存在）。
3. **不引入未定义的标识符。** 新代码引用的每个变量/函数都要先确认定义存在（注意 `.app-header`、`.app` 等选择器对应的变量是否有现成 const）。
4. **改完必须跑防线验证，全绿才算完成：**

   ```
   node frontend/verify.js
   ```

   它会做四层检查：内联脚本语法校验 → 未定义标识符粗扫 → headless Chrome 真跑页面抓未捕获异常 → DOM 冒烟（看板娘必须挂载）。任何一层不过，不许交付、不许提交。
5. **语法绿 ≠ 没坏。** `node --check` 只查语法；运行时 ReferenceError、初始化链中断只有真跑页面才暴露。症状特征：多个模块（看板娘、音乐）同时失效而聊天正常 = 顶层脚本在它们初始化之前抛错中断了。

## 常用命令

| 用途 | 命令 |
|------|------|
| 前端验证防线 | `node frontend/verify.js` |
| 内联脚本单独语法校验 | `node .tmp/check_syntax.js`（如不存在，按 verify.js 里的逻辑重建） |
| 后端编译 | IDEA 里构建，或项目根「启动.bat」（本机 `mvnw.cmd` 在 git-bash 下会挂起，别反复重试） |
| 前端本地预览 | `python -m http.server 8899 --directory frontend`（8081 没有静态页） |

## 验证方法（无浏览器 UI 时）

```
python -m http.server 8899 --directory frontend
"C:/Program Files/Google/Chrome/Application/chrome.exe" --headless=new --disable-gpu ^
  --enable-logging=stderr --v=0 --virtual-time-budget=12000 ^
  --dump-dom http://127.0.0.1:8899/index.html > dom.html 2> console.log
```

从 stderr 的 `INFO:CONSOLE` 行过滤 `Uncaught`；`net::ERR` / `Failed to load resource` 是后端没启动的网络错误，不算 JS 问题。