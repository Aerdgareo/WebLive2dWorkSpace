# ComfyUI 技能导入教程（comfyui-good-anima）

> 适用版本：清月网页看板娘 v=141 及以上（需具备技能库、`runCommand`、`openFile` 能力）
> 技能来源：https://github.com/ShiroEirin/comfyui-good-anima （GPLv3）

本教程讲清楚三件事：**怎么把技能装进清月**、**怎么把出图环境配好**、**装完怎么验证**。

---

## 一、先分清：你要导入的是哪个包

comfyui-good-anima 有两种形态，导入方式完全不同：

| | 清理版 zip | 完整版（GitHub 仓库快照） |
| --- | --- | --- |
| 体积 | 约 26 KB | 约 46 MB（装好后 118 MB） |
| 内容 | 只有文本：SKILL.md + 6 篇 references | 含 `danbooru-tags.exe`（2.8 MB）、`tags_index.sqlite`（29 MB）、CSV、样例图、workflow JSON |
| 导入方式 | ✅ 面板 / API 导入 | ❌ 超限，只能**手动放置** |
| 能做什么 | 出图链路讲解、prompt 组装、排障知识 | 同左 + 真实执行（exe 校验标签、CLI 提交 workflow） |

**为什么完整版不能走面板导入**：导入限额是「压缩包/解压后总量 ≤30 MB、单文件 ≤8 MB」，完整版里的 `tags_index.sqlite`（29 MB）单文件就爆了。面板选中它只会提示「没有可导入的文件（单个文件不超过 30 MB）」。

> 清理版删除了原包中违规指令与露骨示例（默认标签 `nsfw`→`safe`），并补了「没有命令行工具时不要假装执行过」的边界说明。详细删改清单见 `comfyui-skill-clean/导入说明.md`。

---

## 二、方式一：面板导入（推荐，适合清理版）

1. 启动后端（8081），打开页面，进入工作对话顶部的 **「技能库」** 面板
2. 点 **「导入技能包」**，选择 `comfyui-good-anima.zip`（清理版）
3. 同名冲突策略三选一：
   - `同名跳过`（默认）——已有同名技能时不动它
   - `覆盖`——用新包内容替换旧技能（保留原启用状态）
   - `改名`——自动加后缀并存为新技能
4. 导入成功后列表出现 **「ComfyUI Good Anima 生图」**（name 徽标 `comfyui-good-anima`），确认开关为**启用**

也可以走 API（面板底层就是这个接口）：

```bash
# zip 需转 base64 后放入 content 字段
curl -X POST http://127.0.0.1:8081/ai/skills/import \
  -H "Content-Type: application/json" \
  -d '{"filename":"comfyui-good-anima.zip","encoding":"base64","content":"<base64...>","onDuplicate":"overwrite"}'
```

返回体里有 `added` / `updated` / `skipped` / `warnings` / `errors`，非 0 的 `errors` 要逐条看。

### 导入限额速查

| 限制项 | 数值 |
| --- | --- |
| 导入包 / 解压后总量 | ≤ 30 MB |
| 压缩包单个条目 / 单个随包文件 | ≤ 8 MB |
| 单技能随包文件总量 | ≤ 16 MB |
| 随包文件个数 | ≤ 200 个 |
| SKILL.md 单文件 | ≤ 1 MB，正文 ≤ 40 万字符（建议 ≤ 500 行） |
| frontmatter | 必须有 `name`（≤64 字符）与 `description`（≤1024 字符） |

---

## 三、方式二：手动放置（完整版唯一可行方式）

技能库按 **Agent Skills 标准**识别：`~/.qingyue/skills/` 下**每个含 SKILL.md 的目录就是一条技能**。

```bash
# 1. 克隆完整仓库到技能根目录（目录名就是技能目录名）
git clone https://github.com/ShiroEirin/comfyui-good-anima.git \
    ~/.qingyue/skills/comfyui-good-anima

# 2. 确认目录结构（一目录一 SKILL.md，顶层 SKILL.md 是唯一入口）
~/.qingyue/skills/comfyui-good-anima/
  SKILL.md                 ← 顶层入口（何时用、硬约束、三段式链路、环境边界）
  comfyui-animatool/       ← 生图主技能 + references/
  danbooru-tags/           ← 标签校验 + bin/danbooru-tags.exe + csv/sqlite
  comfyui-manager/         ← 执行管理 + workspace/config.json + data/ workflow
  runtime/                 ← 运行产物（outputs/ 出图目录）
```

3. 重启后端（或等技能列表刷新），面板里应看到该技能，手动开启启用开关。

> ⚠️ 原仓库 `comfyui-animatool/SKILL.md` 含违规指令（拒绝条款），完整版克隆后建议手动核对该文件，或直接用清理版内容替换对应段落。

---

## 四、配好出图环境（否则只能聊不能画）

技能装好只是第一步，真实出图还需要本机四件套：

### 1. ComfyUI 本体

启动 ComfyUI，默认按 `http://127.0.0.1:8888` 探测。端口不一致时改技能包里的
`comfyui-manager/workspace/config.json` 的 `url` 字段与实际端口对齐，否则 CLI 会报 offline。

### 2. comfyui-skill CLI

```bash
pip install comfyui-skill-cli
```

**注意坑**：装出来的命令名是 `comfyui-skill`，**没有 `-cli` 后缀**（`comfyui-skill-cli` 只是 PyPI 包名）。清月的 `runCommand` 会合并注册表最新用户 PATH 并扫描 Python Scripts 目录兜底，新装的 CLI **不需要重启后端**就能被找到。

### 3. 自定义节点（缺节点 = 400 missing_node_type）

默认 workflow 依赖以下节点，缺哪个补哪个（用 `deps check` 列缺失清单）：

```bash
cd E:/ComfyUI-aki-v3.2/ComfyUI/custom_nodes
git clone https://github.com/BlackSnowSkill/ANIMA_BOOSTER.git        # AnimaBoosterLoader / AnimaTeaCache
git clone https://github.com/BlackSnowSkill/ComfyUI-BSS_FLSampler.git # FLS_SamplerV4
# RES4LYF 等其余节点按 deps check 提示补装，装完重启 ComfyUI
```

> 原版 README 里的 TeaCache 仓库（daraskme）已失效，用 BlackSnowSkill 的 fork。

### 4. 模型文件路径对齐

workflow 里引用的 LoRA 名字必须和本机 `ComfyUI/models/loras/` 下的**相对路径完全一致（含子目录前缀）**，例如 workflow 写 `anima\xxx.safetensors`，文件就要在 `models/loras/anima/xxx.safetensors`。名字对不上会直接报错。

---

## 五、导入后验证（四步）

对话里直接说「**用 Anima 画一张 xxx**」，她会走完整链路。手动验证则逐条执行：

```bash
# 1. 服务在线检查（--dir 指向技能包 comfyui-manager/workspace）
comfyui-skill --json --dir "<技能目录>/comfyui-manager/workspace" server status

# 2. 依赖检查（节点、模型、目录 11 项全 ready 才能跑）
comfyui-skill deps check --dir "<技能目录>/comfyui-manager/workspace"

# 3. 校验 workflow（不实际出图）
comfyui-skill validate --dir "<技能目录>/comfyui-manager/workspace" --workflow <workflow_id>

# 4. 真实出图，返回 prompt_id
comfyui-skill run --dir "<技能目录>/comfyui-manager/workspace" --workflow <workflow_id> --args '<json>'
```

出图成功后：图片在 `<技能目录>/runtime/comfyui-manager/outputs/anima/<日期>/`（ComfyUI 原生 output 也有一份），清月会用 `openFile` 弹窗展示给你看。

---

## 六、常见问题（FAQ）

| 现象 | 原因与解决 |
| --- | --- |
| 面板提示「没有可导入的文件（单个文件不超过 30 MB）」 | 选的是完整版包。改用清理版 zip 走导入，或手动放置完整版（见方式二） |
| 导入报「已经有同名技能了」 | 面板改冲突策略为覆盖/改名，或 API 传 `onDuplicate:"overwrite"` |
| 导入报「标准技能包里每个技能目录要有一个 SKILL.md」 | zip 里没有含 `SKILL.md` 的目录。检查压缩包顶层结构是否多套了一层文件夹 |
| 她说「用不了命令行」 | 旧对话历史沿袭。`runCommand` 已具备，新开一个对话即可；提示词已明确「不要说用不了」 |
| `validate` 400 `missing_node_type AnimaBoosterLoader` | 缺自定义节点，按第四节第 3 步克隆补装后重启 ComfyUI |
| `server status` 显示 offline | ComfyUI 没启动，或 `config.json` 的 `url` 端口和实际监听端口不一致 |
| 找不到 `comfyui-skill-cli` 命令 | 命令名是 `comfyui-skill`；刚装完就试也不需要重启后端（PATH 动态合并） |
| 出图报 LoRA 不存在 | workflow 里 `lora_name` 与 `models/loras` 实际相对路径不一致，补子目录前缀（如 `anima\`） |
| ComfyUI 启动卡在 AlekPet/Spacy 下载 | 外网受阻，用本机已装模型生成本地缓存到 `~/.local/cache/argos-translate/spacy` |
| 她只给了 prompt 不出图 | 技能「环境边界」设计如此：没有 `runCommand`/ComfyUI 时只交付视觉简报 + prompt + args，不会假装出过图 |

---

## 七、导出与备份

面板 **「导出」** 产出标准 zip（Agent Skills 格式通用，其他支持该标准的工具可直接识别）。
导入时同理，发给别的机器重复「方式一」即可。

数据落盘位置：`~/.qingyue/skills/`，重启不丢；删除单条技能用面板或 `DELETE /ai/skills/{id}`，误删可用 `POST /ai/skills/reset` 恢复内置技能。

---

## 附：相关接口一览

| 接口 | 作用 |
| --- | --- |
| `GET /ai/skills` | 技能列表 |
| `POST /ai/skills/import` | 导入（zip base64 / JSON / 单 MD） |
| `GET /ai/skills/export` | 导出标准 zip |
| `GET /ai/skills/{id}/resource?path=` | 预览随包文件 |
| `POST /ai/skills/{id}/open` | 资源管理器打开技能目录 |
| `POST /ai/skills/reset` | 恢复内置技能 |
