package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 技能库（按 Agent Skills 行业标准组织）。
 *
 * 标准要点：
 * - 一条技能 = 一个目录，目录名就是技能标识 name（小写字母、数字、连字符，1~64 位）；
 * - 目录里必须有 SKILL.md：YAML frontmatter 写 name / description（必填），
 *   可选 license / compatibility / allowed-tools / metadata，下面是 Markdown 正文；
 * - references/、scripts/、assets/ 等随包文件跟 SKILL.md 放在同一目录，按需读取（渐进式披露）：
 *   系统提示词里只有已启用技能的 name + description 索引；模型调用 loadSkill 才取正文；
 *   正文里提到的随包文件再用 readSkillResource 现读；
 * - 导入支持标准技能包 zip（可一次带多条技能和随包文件）、SKILL.md / .md / .txt、旧版 skills.json；
 * - 导出为标准技能包 zip（<name>/SKILL.md + 随包文件），可直接分享给其它支持 Agent Skills 的工具。
 *
 * 存储：
 * - 技能目录：~/.qingyue/skills/<name>/（SKILL.md + 随包文件）
 * - 索引：~/.qingyue/skills.json（v2，只记 id / name / enabled / builtin 这类应用状态）
 * - 旧版平铺 skills.json（v1，每条带 content）启动时自动迁移，原文件备份为 skills.json.v1.bak
 */
@Service
public class SkillsService {

    /** 随包文件摘要（列表用，不含内容） */
    public record Resource(String path, long size) {
    }

    /** 一条技能：标准字段 + 应用状态（启用 / 内置） */
    public record Skill(String id, String name, String title, String description, String content,
                        String license, String compatibility, List<String> allowedTools,
                        Map<String, String> metadata, List<Resource> resources,
                        boolean enabled, boolean builtin) {
    }

    private static final Logger log = LoggerFactory.getLogger(SkillsService.class);

    // ---- Agent Skills 规范与限额 ----
    private static final Pattern NAME_RE = Pattern.compile("^[a-z0-9]+(?:-[a-z0-9]+)*$");
    private static final int MAX_NAME = 64;
    private static final int MAX_TITLE = 80;
    private static final int MAX_DESC = 1024;
    private static final int MAX_LICENSE = 200;
    private static final int MAX_COMPATIBILITY = 500;
    private static final int MAX_CONTENT = 400_000;
    private static final int MAX_SKILL_MD_BYTES = 1024 * 1024;      // 单个 SKILL.md 最大 1 MB
    private static final int MAX_IMPORT_BYTES = 30 * 1024 * 1024;   // 导入包 / 解压后总大小上限 30 MB
    private static final int MAX_ENTRY_BYTES = 8 * 1024 * 1024;     // 压缩包单个条目上限 8 MB
    private static final int MAX_RESOURCE_BYTES = 8 * 1024 * 1024;  // 单个随包文件上限 8 MB
    private static final long MAX_SKILL_BYTES = 16L * 1024 * 1024;  // 单条技能随包文件总大小上限 16 MB
    private static final int MAX_RESOURCES = 200;                   // 单条技能随包文件个数上限
    private static final int MAX_READ_CHARS = 60_000;               // 模型读随包文件时返回的最大字符数
    private static final int MAX_PREVIEW_CHARS = 20_000;            // 页面预览随包文件的最大字符数
    private static final int MAX_BODY_LINES_WARN = 500;             // 行业建议 SKILL.md 不超过 500 行
    private static final int BUILTIN_VERSION = 1;                   // 内置技能版本：升级内置技能时加 1
    private static final Set<String> KNOWN_FRONT_KEYS = Set.of(
            "name", "description", "license", "compatibility", "allowed-tools", "allowedTools", "metadata");

    private static final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final Path stateFile;
    private final Path rootDir;
    /** 所有读写都在 synchronized(this) 里 */
    private final List<Item> items = new ArrayList<>();

    public SkillsService(@Value("${ai.skills.file:}") String storeFileConfig) {
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "skills.json").toString()
                : storeFileConfig;
        this.stateFile = Path.of(path).toAbsolutePath().normalize();
        Path parent = this.stateFile.getParent();
        this.rootDir = (parent == null ? Path.of(".").toAbsolutePath() : parent).resolve("skills").normalize();
        try {
            Files.createDirectories(rootDir);
        } catch (IOException e) {
            log.warn("技能目录创建失败：{}", e.getMessage());
        }
        init();
    }

    // ==================== 对外接口 ====================

    /** 页面用：全部技能 */
    public synchronized List<Skill> list() {
        List<Skill> out = new ArrayList<>(items.size());
        for (Item item : items) {
            out.add(item.toSkill());
        }
        return List.copyOf(out);
    }

    /** 系统提示词用：只列启用技能的 name + description 索引（渐进式披露第一层） */
    public synchronized String contextFor() {
        StringBuilder sb = new StringBuilder();
        for (Item item : items) {
            if (!item.enabled || item.name.isBlank()) {
                continue;
            }
            if (sb.length() == 0) {
                sb.append("\n\n可用技能（Agent Skills 技能库）：遇到适合的任务，先用 loadSkill 读完整说明再照做；"
                        + "技能里提到的随包文件（references/、scripts/、assets/ 等）用 readSkillResource 按需读取；"
                        + "不确定就先 listSkills 看一眼。");
            }
            sb.append("\n- ").append(item.display()).append("（").append(item.name).append("）：")
                    .append(item.description == null || item.description.isBlank() ? "（无简介）" : item.description);
            if (!item.resources.isEmpty()) {
                sb.append("〔随包 ").append(item.resources.size()).append(" 个文件〕");
            }
        }
        return sb.toString();
    }

    /** 按 id / name / 标题找一条启用的技能，返回完整说明 + 随包文件清单 */
    public synchronized String read(String key) {
        if (key == null || key.isBlank()) {
            return "错误：请提供技能名称或编号。";
        }
        String query = key.trim();
        Item found = locate(query);
        if (found == null) {
            return "没有找到技能「" + query + "」。当前技能：" + names();
        }
        if (!found.enabled) {
            return "技能「" + found.display() + "」已被停用，需要先在页面「技能」面板里打开。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("技能：").append(found.display());
        if (!found.display().equals(found.name)) {
            sb.append("（name: ").append(found.name).append("）");
        }
        sb.append("\n用途：").append(found.description);
        if (!found.license.isBlank()) {
            sb.append("\n许可：").append(found.license);
        }
        if (!found.allowedTools.isEmpty()) {
            sb.append("\n建议工具：").append(String.join(" ", found.allowedTools));
        }
        if (found.resources.isEmpty()) {
            sb.append("\n随包文件：无");
        } else {
            sb.append("\n随包文件（需要时用 readSkillResource 读取，skill 传「").append(found.name).append("」）：");
            for (Resource r : found.resources) {
                sb.append("\n- ").append(r.path()).append("（").append(humanSize(r.size())).append("）");
            }
        }
        String content = found.content == null ? "" : found.content.trim();
        sb.append("\n正文：\n").append(content.isEmpty() ? "（这条技能还没写具体步骤）" : content);
        return sb.toString();
    }

    /** 给模型看一眼技能清单 */
    public synchronized String index() {
        if (items.isEmpty()) {
            return "技能库是空的。";
        }
        StringBuilder sb = new StringBuilder("技能库共 " + items.size() + " 条：\n");
        for (Item item : items) {
            sb.append("- ").append(item.display());
            if (!item.display().equals(item.name)) {
                sb.append("（").append(item.name).append("）");
            }
            sb.append(item.enabled ? "" : "（已停用）")
                    .append("：").append(item.description == null ? "" : item.description);
            if (!item.resources.isEmpty()) {
                sb.append("〔随包 ").append(item.resources.size()).append(" 个文件〕");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** 按 id / name 找技能并读取随包文件（模型用） */
    public synchronized String readResource(String skillKey, String relPath) {
        if (skillKey == null || skillKey.isBlank()) {
            return "错误：请提供技能名称或编号。";
        }
        Item item = locate(skillKey.trim());
        if (item == null) {
            return "没有找到技能「" + skillKey + "」。当前技能：" + names();
        }
        if (!item.enabled) {
            return "技能「" + item.display() + "」已被停用，需要先在页面「技能」面板里打开。";
        }
        if (relPath == null || relPath.isBlank()) {
            return "错误：请提供随包文件路径（例如 references/xxx.md）。" + resourceHint(item);
        }
        try {
            Path dir = rootDir.resolve(item.name).normalize();
            Path file = resolveResource(item, relPath);
            byte[] bytes = Files.readAllBytes(file);
            String rel = dir.relativize(file).toString().replace('\\', '/');
            if (isBinary(bytes)) {
                return "技能「" + item.name + "」的随包文件 " + rel + " 是二进制文件（" + humanSize(bytes.length) + "），不能按文本读取。";
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            int fullLen = text.length();
            boolean truncated = fullLen > MAX_READ_CHARS;
            if (truncated) {
                text = text.substring(0, MAX_READ_CHARS);
            }
            return "技能 " + item.name + " 的随包文件 " + rel + "（" + humanSize(bytes.length) + "）：\n"
                    + text + (truncated ? "\n\n…（只显示了前 " + MAX_READ_CHARS + " 个字符，全文共 " + fullLen + " 个字符）" : "");
        } catch (IllegalArgumentException e) {
            return "读取失败：" + e.getMessage() + resourceHint(item);
        } catch (IOException e) {
            return "读取失败：" + relPath + "：" + e.getMessage();
        }
    }

    /** 页面预览随包文件 */
    public synchronized Map<String, Object> resourcePreview(String idOrName, String relPath) {
        Item item = findAny(idOrName);
        if (item == null) {
            throw new IllegalArgumentException("技能不存在：" + idOrName);
        }
        if (relPath == null || relPath.isBlank()) {
            throw new IllegalArgumentException("请提供随包文件路径");
        }
        try {
            Path dir = rootDir.resolve(item.name).normalize();
            Path file = resolveResource(item, relPath);
            byte[] bytes = Files.readAllBytes(file);
            String rel = dir.relativize(file).toString().replace('\\', '/');
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("skill", item.name);
            result.put("path", rel);
            result.put("size", bytes.length);
            boolean binary = isBinary(bytes);
            result.put("binary", binary);
            if (!binary) {
                String text = new String(bytes, StandardCharsets.UTF_8);
                boolean truncated = text.length() > MAX_PREVIEW_CHARS;
                result.put("truncated", truncated);
                result.put("text", truncated ? text.substring(0, MAX_PREVIEW_CHARS) : text);
            }
            return result;
        } catch (IOException e) {
            throw new IllegalArgumentException("读取失败：" + e.getMessage());
        }
    }

    /** 新建技能 */
    public synchronized Skill create(Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        Map<String, String> metadata = metaOf(b.get("metadata"));
        String titleIn = clean(text(b.get("title")), MAX_TITLE);
        if (titleIn.isEmpty()) {
            titleIn = clean(metadata.getOrDefault("title", ""), MAX_TITLE);
        }
        String nameIn = text(b.get("name"));
        if (titleIn.isEmpty() && nameIn.isEmpty()) {
            throw new IllegalArgumentException("技能名称不能为空");
        }
        String name;
        if (!nameIn.isEmpty()) {
            String norm = normalizeName(nameIn);
            if (norm == null) {
                throw new IllegalArgumentException("技能标识 name 不符合规范：只能用小写字母、数字、连字符（1~64 位，不能以 - 开头/结尾或出现 --）");
            }
            name = norm;
            if (nameTaken(name, null)) {
                throw new IllegalArgumentException("已经有同名技能了：" + name);
            }
        } else {
            name = slugFor(titleIn, null);
        }
        String title = titleIn.isEmpty() ? name : titleIn;

        String description = clean(text(b.get("description")), Integer.MAX_VALUE);
        if (description.isEmpty()) {
            throw new IllegalArgumentException("用途（description）不能为空：写清这条技能做什么、什么时候用");
        }
        if (description.length() > MAX_DESC) {
            throw new IllegalArgumentException("用途（description）不能超过 " + MAX_DESC + " 个字符（当前 " + description.length() + "）");
        }
        String content = textRaw(b.get("content"));
        checkBodyLength(content);
        String license = clean(text(b.get("license")), MAX_LICENSE);
        String compatibility = checkCompatibility(text(b.get("compatibility")));
        List<String> allowedTools = parseTools(b.containsKey("allowedTools") ? b.get("allowedTools") : b.get("allowed-tools"));

        Draft d = new Draft();
        d.name = name;
        d.title = title;
        d.description = description;
        d.content = content;
        d.license = license;
        d.compatibility = compatibility;
        d.allowedTools = allowedTools;
        d.metadata = metadata;
        d.enabled = bool(b.get("enabled"), true);

        Item item = new Item();
        item.id = newId();
        item.builtin = false;
        try {
            installNewItem(item, d);
        } catch (IOException e) {
            throw new IllegalStateException("技能保存失败：" + e.getMessage());
        }
        items.add(item);
        save();
        return item.toSkill();
    }

    /** 修改技能：只改传上来的字段；只传 enabled 时只切开关 */
    public synchronized Skill update(String id, Map<String, Object> body) {
        int index = indexById(id);
        if (index < 0) {
            throw new IllegalArgumentException("技能不存在：" + id);
        }
        Map<String, Object> b = body == null ? Map.of() : body;
        Item old = items.get(index);
        boolean onlyToggle = b.containsKey("enabled");
        for (String key : b.keySet()) {
            if (!"enabled".equals(key)) {
                onlyToggle = false;
                break;
            }
        }
        if (onlyToggle) {
            old.enabled = bool(b.get("enabled"), old.enabled);
            save();
            return old.toSkill();
        }

        String name = old.name;
        if (b.containsKey("name")) {
            String raw = text(b.get("name"));
            if (raw.isEmpty()) {
                throw new IllegalArgumentException("技能标识 name 不能为空");
            }
            String norm = normalizeName(raw);
            if (norm == null) {
                throw new IllegalArgumentException("技能标识 name 不符合规范：只能用小写字母、数字、连字符（1~64 位，不能以 - 开头/结尾或出现 --）");
            }
            if (nameTaken(norm, old.id)) {
                throw new IllegalArgumentException("已经有同名技能了：" + norm);
            }
            name = norm;
        }
        String title = old.display();
        if (b.containsKey("title")) {
            String t = clean(text(b.get("title")), MAX_TITLE);
            title = t.isEmpty() ? name : t;
        } else if (!name.equals(old.name) && old.display().equals(old.name)) {
            title = name;
        }
        String description = old.description;
        if (b.containsKey("description")) {
            description = clean(text(b.get("description")), Integer.MAX_VALUE);
            if (description.isEmpty()) {
                throw new IllegalArgumentException("用途（description）不能为空：写清这条技能做什么、什么时候用");
            }
            if (description.length() > MAX_DESC) {
                throw new IllegalArgumentException("用途（description）不能超过 " + MAX_DESC + " 个字符（当前 " + description.length() + "）");
            }
        }
        String content = old.content;
        if (b.containsKey("content")) {
            content = textRaw(b.get("content"));
            checkBodyLength(content);
        }
        String license = b.containsKey("license") ? clean(text(b.get("license")), MAX_LICENSE) : old.license;
        String compatibility = b.containsKey("compatibility") ? checkCompatibility(text(b.get("compatibility"))) : old.compatibility;
        List<String> allowedTools = old.allowedTools;
        if (b.containsKey("allowedTools") || b.containsKey("allowed-tools")) {
            allowedTools = parseTools(b.containsKey("allowedTools") ? b.get("allowedTools") : b.get("allowed-tools"));
        }
        Map<String, String> metadata = b.containsKey("metadata") ? metaOf(b.get("metadata")) : new LinkedHashMap<>(old.metadata);
        boolean enabled = b.containsKey("enabled") ? bool(b.get("enabled"), old.enabled) : old.enabled;

        Draft d = new Draft();
        d.name = name;
        d.title = title;
        d.description = description;
        d.content = content;
        d.license = license;
        d.compatibility = compatibility;
        d.allowedTools = allowedTools;
        d.metadata = metadata;
        d.extra = new LinkedHashMap<>(old.extra);
        d.enabled = enabled;

        Item next = new Item();
        next.id = old.id;
        next.builtin = old.builtin;
        applyDraft(next, d);

        Path oldDir = rootDir.resolve(old.name).normalize();
        Path newDir = rootDir.resolve(name).normalize();
        boolean renamed = !name.equals(old.name);
        if (renamed) {
            try {
                if (Files.exists(newDir)) {
                    throw new IllegalArgumentException("目标目录已存在：" + newDir);
                }
                Files.move(oldDir, newDir);
            } catch (IOException e) {
                throw new IllegalStateException("技能目录改名失败：" + e.getMessage());
            }
        }
        try {
            writeSkillMd(newDir, next);
        } catch (IOException e) {
            if (renamed) {
                try {
                    Files.move(newDir, oldDir);
                } catch (IOException ignored) {
                    // 回滚失败时保留现状，至少索引没动
                }
            }
            throw new IllegalStateException("技能保存失败：" + e.getMessage());
        }
        next.resources = scanResources(newDir);
        items.set(index, next);
        save();
        return next.toSkill();
    }

    public synchronized void delete(String id) {
        int index = indexById(id);
        if (index < 0) {
            throw new IllegalArgumentException("技能不存在：" + id);
        }
        Item item = items.remove(index);
        Path dir = rootDir.resolve(item.name).normalize();
        if (dir.startsWith(rootDir) && !dir.equals(rootDir)) {
            deleteTree(dir);
        }
        save();
    }

    /** 在系统文件管理器里打开某条技能的目录（目录里就是 SKILL.md 和随包文件，方便手工放/改文件） */
    public synchronized Map<String, Object> openFolder(String id) {
        int index = indexById(id);
        if (index < 0) {
            throw new IllegalArgumentException("技能不存在：" + id);
        }
        Item item = items.get(index);
        Path dir = rootDir.resolve(item.name).normalize();
        if (!dir.startsWith(rootDir) || !Files.isDirectory(dir)) {
            throw new IllegalArgumentException("技能目录不存在：" + item.name);
        }
        openInShell(dir);
        return folderResult(dir);
    }

    /** 在系统文件管理器里打开技能库根目录（~/.qingyue/skills） */
    public synchronized Map<String, Object> openRootFolder() {
        try {
            Files.createDirectories(rootDir);
        } catch (IOException e) {
            throw new IllegalStateException("技能库目录创建失败：" + e.getMessage());
        }
        openInShell(rootDir);
        return folderResult(rootDir);
    }

    private static Map<String, Object> folderResult(Path dir) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("path", dir.toAbsolutePath().toString());
        return out;
    }

    private static void openInShell(Path dir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String target = dir.toAbsolutePath().toString();
        try {
            if (os.contains("win")) {
                // 后台隐藏启动的 JVM 直接调 explorer.exe 会继承隐藏窗口状态导致不弹窗，
                // 经 cmd start 走 ShellExecute，以普通窗口打开目录；等进程结束再返回，确保窗口已拉起。
                ProcessBuilder pb = new ProcessBuilder("cmd.exe", "/c", "start", "", target);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                boolean done;
                try {
                    done = p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    done = false;
                }
                if (done) {
                    p.getInputStream().readAllBytes();
                } else {
                    p.destroy();
                }
                return;
            }
            ProcessBuilder pb = os.contains("mac")
                    ? new ProcessBuilder("open", target)
                    : new ProcessBuilder("xdg-open", target);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("无法打开文件管理器：" + e.getMessage());
        }
    }

    /** 把内置技能补回来（已存在的同名技能不动） */
    public synchronized List<Skill> restoreBuiltins() {
        installBuiltins(Set.of());
        save();
        return list();
    }

    /**
     * 导入技能包。body 支持：
     * - filename：原始文件名（用来判断 .json / .md / .zip）
     * - content：文本内容，或 zip 的 base64（可带 data:...;base64, 前缀）
     * - encoding：text（默认）/ base64
     * - onDuplicate：skip（默认，跳过同名）/ overwrite（覆盖同名）/ rename（自动改名）
     */
    public synchronized Map<String, Object> importPack(Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String filename = text(b.get("filename"));
        String content = b.get("content") == null ? "" : String.valueOf(b.get("content"));
        String encoding = text(b.get("encoding"));
        String onDuplicate = text(b.get("onDuplicate")).toLowerCase(Locale.ROOT);
        if (onDuplicate.isEmpty()) {
            onDuplicate = "skip";
        }
        if (content.isBlank()) {
            throw new IllegalArgumentException("文件内容为空");
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        boolean isZip = lower.endsWith(".zip") || "base64".equalsIgnoreCase(encoding);
        String leading = content.stripLeading();
        boolean looksJson = lower.endsWith(".json") || leading.startsWith("{") || leading.startsWith("[");

        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<Draft> drafts = new ArrayList<>();

        if (isZip) {
            byte[] bytes = decodeBase64(content);
            if (bytes.length > MAX_IMPORT_BYTES) {
                throw new IllegalArgumentException("压缩包不能超过 " + (MAX_IMPORT_BYTES / 1024 / 1024) + " MB");
            }
            ZipRead zr = new ZipRead();
            readZip(bytes, zr, warnings);
            drafts.addAll(zr.drafts);
            for (PackDoc pd : zr.docs) {
                try {
                    drafts.add(draftFromDoc(pd.raw, pd.label, pd.folderName, pd.loose, pd.resources, warnings));
                } catch (IllegalArgumentException e) {
                    errors.add(pd.label + "：" + e.getMessage());
                }
            }
            if (drafts.isEmpty() && errors.isEmpty()) {
                throw new IllegalArgumentException("没有从压缩包里读到可用的技能（标准技能包里每个技能目录要有一个 SKILL.md）");
            }
        } else if (looksJson) {
            try {
                drafts.addAll(parseJsonDrafts(content, warnings));
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("JSON 解析失败：" + e.getMessage());
            }
            if (drafts.isEmpty()) {
                throw new IllegalArgumentException("没有从 JSON 里读到可用的技能");
            }
        } else {
            String label = filename.isEmpty() ? "SKILL.md" : filename;
            drafts.add(draftFromDoc(content, label, stripExt(label), true, null, warnings));
        }

        int added = 0;
        int updated = 0;
        int skipped = 0;
        List<String> imported = new ArrayList<>();
        for (Draft d : drafts) {
            int idx = findByNameIndex(d.name);
            if (idx >= 0) {
                Item old = items.get(idx);
                if ("overwrite".equals(onDuplicate)) {
                    d.enabled = old.enabled;
                    Item next = new Item();
                    next.id = old.id;
                    next.builtin = old.builtin;
                    try {
                        installNewItem(next, d);
                    } catch (IOException | IllegalArgumentException e) {
                        errors.add(d.label + "：" + e.getMessage());
                        continue;
                    }
                    items.set(idx, next);
                    updated++;
                    imported.add(next.display());
                } else if ("rename".equals(onDuplicate)) {
                    Draft copy = d.copy();
                    copy.name = uniqueName(d.name);
                    Item next = new Item();
                    next.id = newId();
                    next.builtin = false;
                    try {
                        installNewItem(next, copy);
                    } catch (IOException | IllegalArgumentException e) {
                        errors.add(d.label + "：" + e.getMessage());
                        continue;
                    }
                    items.add(next);
                    added++;
                    imported.add(next.display());
                } else {
                    skipped++;
                }
            } else {
                Item next = new Item();
                next.id = newId();
                next.builtin = false;
                try {
                    installNewItem(next, d);
                } catch (IOException | IllegalArgumentException e) {
                    errors.add(d.label + "：" + e.getMessage());
                    continue;
                }
                items.add(next);
                added++;
                imported.add(next.display());
            }
        }
        if (added + updated > 0) {
            save();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("added", added);
        result.put("updated", updated);
        result.put("skipped", skipped);
        result.put("imported", imported);
        result.put("errors", errors);
        result.put("warnings", warnings);
        result.put("skills", list());
        return result;
    }

    /** 导出标准技能包 zip：<name>/SKILL.md + 随包文件 */
    public synchronized byte[] exportZip() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (Item item : items) {
                Path dir = rootDir.resolve(item.name).normalize();
                Path md = dir.resolve("SKILL.md");
                byte[] mdBytes = Files.isRegularFile(md)
                        ? Files.readAllBytes(md)
                        : buildSkillMd(item).getBytes(StandardCharsets.UTF_8);
                putZipEntry(zip, item.name + "/SKILL.md", mdBytes);
                for (Resource r : scanResources(dir)) {
                    Path f = dir.resolve(r.path()).normalize();
                    if (f.startsWith(dir) && Files.isRegularFile(f)) {
                        putZipEntry(zip, item.name + "/" + r.path(), Files.readAllBytes(f));
                    }
                }
            }
            zip.finish();
        } catch (IOException e) {
            throw new IllegalStateException("导出技能包失败：" + e.getMessage());
        }
        return bos.toByteArray();
    }

    // ==================== 初始化 / 迁移 ====================

    private void init() {
        Set<String> disabledBuiltins = new HashSet<>();
        boolean hasState = Files.isRegularFile(stateFile);
        boolean needBuiltins = !hasState;
        if (hasState) {
            try {
                Map<String, Object> root = mapper.readValue(Files.readString(stateFile, StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() {
                        });
                Object raw = root == null ? null : root.get("skills");
                int version = root != null && root.get("version") instanceof Number n ? n.intValue() : 1;
                int builtinVersion = root != null && root.get("builtinVersion") instanceof Number n ? n.intValue() : 0;
                boolean legacy = version < 2;
                if (!legacy && raw instanceof List<?> list) {
                    for (Object o : list) {
                        if (o instanceof Map<?, ?> m && m.containsKey("content")) {
                            legacy = true;
                            break;
                        }
                    }
                }
                needBuiltins = legacy || builtinVersion < BUILTIN_VERSION;
                if (legacy) {
                    disabledBuiltins = migrateLegacy(raw instanceof List<?> l ? l : List.of());
                } else if (raw instanceof List<?> list) {
                    List<String> warnings = new ArrayList<>();
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) {
                            continue;
                        }
                        String name = normalizeName(text(m.get("name")));
                        if (name == null) {
                            continue;
                        }
                        Item item = readFolderItem(rootDir.resolve(name), name, text(m.get("id")),
                                bool(m.get("enabled"), true), bool(m.get("builtin"), false), warnings);
                        if (item != null) {
                            items.add(item);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("技能索引读取失败，改按技能目录重建：{}", e.getMessage());
            }
        }
        adoptFolders();
        if (needBuiltins) {
            installBuiltins(disabledBuiltins);
        }
        try {
            save();
        } catch (Exception e) {
            log.warn("技能索引保存失败：{}", e.getMessage());
        }
    }

    /** 旧版平铺 skills.json（每条带 content）→ 目录式技能 */
    private Set<String> migrateLegacy(List<?> rawList) {
        Set<String> disabled = new HashSet<>();
        try {
            Files.copy(stateFile, stateFile.resolveSibling(stateFile.getFileName().toString() + ".v1.bak"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("旧技能库备份失败：{}", e.getMessage());
        }
        Map<String, String> builtinByOldId = Map.of(
                "builtin-zip", "zip-archive",
                "builtin-research", "web-research",
                "builtin-file-ops", "workspace-file-ops");
        for (Object o : rawList) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String oldId = text(m.get("id"));
            String oldName = text(m.get("name"));
            boolean oldBuiltin = bool(m.get("builtin"), false);
            boolean oldEnabled = bool(m.get("enabled"), true);
            if (oldBuiltin || oldId.startsWith("builtin-")) {
                String target = builtinByOldId.get(oldId);
                if (target == null) {
                    for (BuiltinDef def : builtinDefs()) {
                        if (def.title().equals(oldName)) {
                            target = def.name();
                            break;
                        }
                    }
                }
                if (target != null && !oldEnabled) {
                    disabled.add(target);
                }
                continue;
            }
            String content = textRaw(m.get("content"));
            if (oldName.isEmpty() && content.isEmpty()) {
                continue;
            }
            Draft d = new Draft();
            d.title = clean(oldName.isEmpty() ? "未命名技能" : oldName, MAX_TITLE);
            d.name = slugFor(d.title, oldId);
            d.content = content.length() > MAX_CONTENT ? content.substring(0, MAX_CONTENT) : content;
            String desc = clean(text(m.get("description")), MAX_DESC);
            if (desc.isEmpty()) {
                desc = clean(firstParagraph(content), MAX_DESC);
            }
            if (desc.isEmpty()) {
                desc = d.title;
            }
            d.description = desc;
            d.enabled = oldEnabled;
            Item item = new Item();
            item.id = oldId.isBlank() || indexById(oldId) >= 0 ? newId() : oldId;
            item.builtin = false;
            try {
                installNewItem(item, d);
                items.add(item);
                log.info("技能库迁移：{} → 目录 {}", oldName, item.name);
            } catch (Exception e) {
                log.warn("技能库迁移失败（{}）：{}", oldName, e.getMessage());
            }
        }
        return disabled;
    }

    /** 扫描 ~/.qingyue/skills/ 里手工放进去、还没登记的标准技能目录 */
    private void adoptFolders() {
        if (!Files.isDirectory(rootDir)) {
            return;
        }
        List<String> warnings = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(rootDir)) {
            for (Path dir : ds) {
                if (!Files.isDirectory(dir) || Files.isSymbolicLink(dir)) {
                    continue;
                }
                String name = dir.getFileName().toString();
                if (name.startsWith(".")) {
                    continue;
                }
                if (name.length() > MAX_NAME || !NAME_RE.matcher(name).matches()) {
                    log.warn("技能目录 {} 的名字不符合规范（小写字母、数字、连字符），已忽略", name);
                    continue;
                }
                if (findByNameIndex(name) >= 0 || findById(name, false) >= 0) {
                    continue;
                }
                if (!Files.isRegularFile(dir.resolve("SKILL.md"))) {
                    continue;
                }
                Item item = readFolderItem(dir, name, null, true, false, warnings);
                if (item != null) {
                    items.add(item);
                    log.info("技能库发现目录 {}，已收录", name);
                }
            }
        } catch (IOException e) {
            log.warn("扫描技能目录失败：{}", e.getMessage());
        }
    }

    private void installBuiltins(Set<String> disabled) {
        for (BuiltinDef def : builtinDefs()) {
            if (findByNameIndex(def.name()) >= 0) {
                continue;
            }
            Path dir = rootDir.resolve(def.name());
            if (Files.exists(dir)) {
                continue; // 目录已被占用（手工维护或读取失败），不覆盖用户文件
            }
            Draft d = new Draft();
            d.name = def.name();
            d.title = def.title();
            d.description = def.description();
            d.content = def.content();
            d.enabled = !disabled.contains(def.name());
            Item item = new Item();
            item.id = "builtin-" + def.name();
            item.builtin = true;
            try {
                installNewItem(item, d);
                items.add(item);
            } catch (Exception e) {
                log.warn("内置技能 {} 写入失败：{}", def.name(), e.getMessage());
            }
        }
    }

    private Item readFolderItem(Path dir, String name, String id, boolean enabled, boolean builtin, List<String> warnings) {
        Path md = dir.resolve("SKILL.md");
        if (!Files.isRegularFile(md)) {
            return null;
        }
        try {
            if (Files.size(md) > MAX_SKILL_MD_BYTES) {
                log.warn("技能 {} 的 SKILL.md 超过 1 MB，跳过", name);
                return null;
            }
            String raw = Files.readString(md, StandardCharsets.UTF_8);
            Draft d = draftFromDoc(raw, name, name, false, null, warnings);
            Item item = new Item();
            item.id = id == null || id.isBlank() ? newId() : id;
            item.builtin = builtin;
            applyDraft(item, d);
            item.name = name; // 目录名才是技能标识
            item.enabled = enabled;
            item.resources = scanResources(dir);
            return item;
        } catch (Exception e) {
            log.warn("技能 {} 读取失败：{}", name, e.getMessage());
            return null;
        }
    }

    // ==================== 技能文件写入 / 读取 ====================

    private void applyDraft(Item item, Draft d) {
        item.name = d.name;
        item.title = d.title == null ? d.name : d.title;
        item.description = d.description == null ? "" : d.description;
        item.content = d.content == null ? "" : d.content;
        item.license = d.license == null ? "" : d.license;
        item.compatibility = d.compatibility == null ? "" : d.compatibility;
        item.allowedTools = d.allowedTools == null ? new ArrayList<>() : new ArrayList<>(d.allowedTools);
        item.metadata = d.metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(d.metadata);
        item.metadata.remove("title");
        if (!item.title.isBlank() && !item.title.equals(item.name)) {
            item.metadata.put("title", item.title);
        }
        item.extra = d.extra == null ? new LinkedHashMap<>() : new LinkedHashMap<>(d.extra);
        item.enabled = d.enabled;
    }

    private void installNewItem(Item item, Draft d) throws IOException {
        Path dir = rootDir.resolve(d.name).normalize();
        if (!dir.startsWith(rootDir) || dir.equals(rootDir)) {
            throw new IllegalArgumentException("非法的技能目录：" + d.name);
        }
        deleteTree(dir);
        Files.createDirectories(dir);
        applyDraft(item, d);
        writeSkillMd(dir, item);
        if (d.resources != null) {
            for (Map.Entry<String, byte[]> e : d.resources.entrySet()) {
                String rel = e.getKey().replace('\\', '/');
                if (!safeResourcePath(rel)) {
                    continue;
                }
                Path target = dir.resolve(rel).normalize();
                if (!target.startsWith(dir) || target.equals(dir)) {
                    continue;
                }
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.write(target, e.getValue());
            }
        }
        item.resources = scanResources(dir);
    }

    private void writeSkillMd(Path dir, Item item) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), buildSkillMd(item), StandardCharsets.UTF_8);
    }

    private String buildSkillMd(Item item) {
        Map<String, Object> fm = new LinkedHashMap<>();
        fm.put("name", item.name);
        fm.put("description", item.description);
        if (item.license != null && !item.license.isBlank()) {
            fm.put("license", item.license);
        }
        if (item.compatibility != null && !item.compatibility.isBlank()) {
            fm.put("compatibility", item.compatibility);
        }
        if (item.allowedTools != null && !item.allowedTools.isEmpty()) {
            fm.put("allowed-tools", String.join(" ", item.allowedTools));
        }
        Map<String, String> meta = new LinkedHashMap<>(item.metadata == null ? Map.of() : item.metadata);
        meta.remove("title");
        if (item.title != null && !item.title.isBlank() && !item.title.equals(item.name)) {
            meta.put("title", item.title);
        }
        if (!meta.isEmpty()) {
            fm.put("metadata", meta);
        }
        if (item.extra != null) {
            for (Map.Entry<String, Object> e : item.extra.entrySet()) {
                if (e.getKey() != null && !KNOWN_FRONT_KEYS.contains(e.getKey()) && !fm.containsKey(e.getKey())) {
                    fm.put(e.getKey(), e.getValue());
                }
            }
        }
        DumperOptions opts = new DumperOptions();
        opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        opts.setWidth(1_000_000);
        opts.setIndent(2);
        opts.setAllowUnicode(true);
        opts.setLineBreak(DumperOptions.LineBreak.UNIX);
        opts.setPrettyFlow(false);
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(opts), opts, new LoaderOptions());
        String y = yaml.dump(fm);
        if (y == null) {
            y = "";
        }
        if (y.startsWith("---\n")) {
            y = y.substring(4);
        } else if (y.startsWith("--- ")) {
            y = y.substring(4);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("---\n").append(y);
        if (!y.isEmpty() && !y.endsWith("\n")) {
            sb.append("\n");
        }
        sb.append("---\n\n");
        String body = item.content == null ? "" : item.content.trim();
        if (!body.isEmpty()) {
            sb.append(body).append("\n");
        }
        return sb.toString();
    }

    private List<Resource> scanResources(Path dir) {
        List<Resource> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> walk = Files.walk(dir, 8)) {
            walk.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).forEach(p -> {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (rel.equalsIgnoreCase("SKILL.md") || hasHiddenSegment(rel)) {
                    return;
                }
                try {
                    out.add(new Resource(rel, Files.size(p)));
                } catch (IOException ignored) {
                    // 读不到大小的文件就不列
                }
            });
        } catch (IOException ignored) {
            // 目录读不了就当没有随包文件
        }
        out.sort(Comparator.comparing(Resource::path));
        return out;
    }

    private Path resolveResource(Item item, String relPath) {
        String rel = relPath.replace('\\', '/').trim();
        while (rel.startsWith("./")) {
            rel = rel.substring(2);
        }
        if (!safeResourcePath(rel)) {
            throw new IllegalArgumentException("随包文件路径不合法：" + relPath);
        }
        Path dir = rootDir.resolve(item.name).normalize();
        Path file = dir.resolve(rel).normalize();
        if (!file.startsWith(dir) || file.equals(dir)) {
            throw new IllegalArgumentException("随包文件路径不合法：" + relPath);
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("随包文件不存在：" + rel);
        }
        return file;
    }

    private String resourceHint(Item item) {
        if (item.resources.isEmpty()) {
            return "（这条技能没有随包文件）";
        }
        List<String> names = new ArrayList<>();
        for (Resource r : item.resources) {
            if (names.size() >= 8) {
                names.add("…");
                break;
            }
            names.add(r.path());
        }
        return "（可用文件：" + String.join("、", names) + "）";
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 单个文件删不掉就跳过
                }
            });
        } catch (IOException ignored) {
            // 目录读不了就不处理
        }
    }

    // ==================== SKILL.md 解析 ====================

    private static final class ParsedDoc {
        final Map<String, Object> front;
        final String body;

        ParsedDoc(Map<String, Object> front, String body) {
            this.front = front;
            this.body = body;
        }
    }

    /** 拆出 YAML frontmatter（--- ... ---）和正文；frontmatter 用真正的 YAML 解析器（支持多行、引号、列表、嵌套） */
    private static ParsedDoc parseDoc(String raw) {
        String s = raw == null ? "" : raw;
        if (s.startsWith("\uFEFF")) {
            s = s.substring(1);
        }
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        String lead = s.stripLeading();
        if (!lead.startsWith("---")) {
            return new ParsedDoc(new LinkedHashMap<>(), lead.strip());
        }
        int firstNl = lead.indexOf('\n');
        String firstLine = firstNl < 0 ? lead : lead.substring(0, firstNl);
        if (!firstLine.trim().equals("---")) {
            return new ParsedDoc(new LinkedHashMap<>(), lead.strip());
        }
        String[] lines = (firstNl < 0 ? "" : lead.substring(firstNl + 1)).split("\n", -1);
        int close = -1;
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.equals("---") || t.equals("...")) {
                close = i;
                break;
            }
        }
        if (close < 0) {
            return new ParsedDoc(new LinkedHashMap<>(), lead.strip());
        }
        String header = String.join("\n", Arrays.copyOfRange(lines, 0, close));
        String body = String.join("\n", Arrays.copyOfRange(lines, close + 1, lines.length)).strip();
        Map<String, Object> front = new LinkedHashMap<>();
        if (!header.isBlank()) {
            try {
                LoaderOptions lo = new LoaderOptions();
                lo.setCodePointLimit(1_000_000);
                lo.setMaxAliasesForCollections(50);
                Object loaded = new Yaml(new SafeConstructor(lo)).load(header);
                if (loaded instanceof Map<?, ?> m) {
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        if (e.getKey() != null) {
                            front.put(String.valueOf(e.getKey()).trim(), e.getValue());
                        }
                    }
                } else if (loaded != null) {
                    throw new IllegalArgumentException("frontmatter 不是键值对");
                }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                String msg = String.valueOf(e.getMessage());
                int nl = msg.indexOf('\n');
                throw new IllegalArgumentException("YAML 解析失败：" + (nl > 0 ? msg.substring(0, nl) : msg));
            }
        }
        return new ParsedDoc(front, body);
    }

    /** 把一份 SKILL.md（或散装 md）解析并校验成 Draft；不合规的地方抛 IllegalArgumentException */
    private Draft draftFromDoc(String raw, String label, String folderName, boolean looseName,
                               Map<String, byte[]> resources, List<String> warnings) {
        ParsedDoc doc = parseDoc(raw);
        Map<String, Object> front = doc.front;
        Draft d = new Draft();
        d.label = label == null ? "" : label;
        d.resources = resources == null ? new LinkedHashMap<>() : resources;

        // ---- name（规范：小写字母、数字、连字符，1~64，必须与目录名一致） ----
        String rawName = sval(front.get("name"));
        String name;
        if (!rawName.isEmpty()) {
            String norm = normalizeName(rawName);
            if (norm != null) {
                if (!norm.equals(rawName)) {
                    warnings.add(label + "：name 已规范化为「" + norm + "」");
                }
                name = norm;
            } else if (looseName) {
                name = slugFor(folderName == null || folderName.isBlank() ? stripExt(label) : folderName, null);
                warnings.add(label + "：name「" + rawName + "」不符合规范，已改用「" + name + "」");
            } else {
                String fromFolder = normalizeName(folderName == null ? "" : folderName);
                if (fromFolder != null) {
                    name = fromFolder;
                    warnings.add(label + "：name「" + rawName + "」不符合规范（只能用小写字母、数字、连字符），已改用目录名「" + name + "」");
                } else {
                    throw new IllegalArgumentException("name 不符合 Agent Skills 规范（小写字母、数字、连字符，1~64 位）：" + rawName);
                }
            }
        } else {
            String fromFolder = normalizeName(folderName == null ? "" : folderName);
            if (fromFolder != null) {
                name = fromFolder;
                if (!looseName) {
                    warnings.add(label + "：frontmatter 缺少 name，已使用目录名「" + name + "」");
                }
            } else if (looseName) {
                name = slugFor(folderName == null || folderName.isBlank() ? stripExt(label) : folderName, null);
                warnings.add(label + "：frontmatter 缺少 name，已自动生成「" + name + "」");
            } else {
                throw new IllegalArgumentException("SKILL.md 缺少 frontmatter name（小写字母、数字、连字符，1~64 位）");
            }
        }
        d.name = name;

        // ---- metadata / title ----
        Map<String, String> metadata = new LinkedHashMap<>();
        Object metaRaw = front.get("metadata");
        if (metaRaw instanceof Map<?, ?> mm) {
            for (Map.Entry<?, ?> e : mm.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    metadata.put(String.valueOf(e.getKey()).trim(), String.valueOf(e.getValue()).trim());
                }
            }
        }
        d.metadata = metadata;
        String title = clean(metadata.getOrDefault("title", ""), MAX_TITLE);
        if (title.isEmpty()) {
            title = clean(headingOf(doc.body), MAX_TITLE);
        }
        if (title.isEmpty()) {
            title = name;
        }
        d.title = title;

        // ---- description（必填，≤1024 字符） ----
        String rawDesc = sval(front.get("description"));
        String desc = clean(rawDesc, Integer.MAX_VALUE);
        boolean derived = false;
        if (desc.isEmpty()) {
            desc = clean(deriveDescription(doc.body), MAX_DESC);
            derived = !desc.isEmpty();
            if (derived) {
                warnings.add(label + "：缺少 description（用途），已从正文首段补了一句");
            }
        }
        if (desc.isEmpty()) {
            throw new IllegalArgumentException("缺少 description（用途）：写清这条技能做什么、什么时候用");
        }
        if (desc.length() > MAX_DESC) {
            if (!derived) {
                throw new IllegalArgumentException("description 超过 " + MAX_DESC + " 个字符（当前 " + desc.length() + "）");
            }
            desc = desc.substring(0, MAX_DESC).trim();
        }
        d.description = desc;

        // ---- 可选字段 ----
        d.license = clean(sval(front.get("license")), MAX_LICENSE);
        String compat = clean(sval(front.get("compatibility")), Integer.MAX_VALUE);
        if (compat.length() > MAX_COMPATIBILITY) {
            compat = compat.substring(0, MAX_COMPATIBILITY).trim();
            warnings.add(label + "：compatibility 超过 " + MAX_COMPATIBILITY + " 个字符，已截断");
        }
        d.compatibility = compat;
        d.allowedTools = parseTools(front.containsKey("allowed-tools") ? front.get("allowed-tools") : front.get("allowedTools"));
        for (Map.Entry<String, Object> e : front.entrySet()) {
            String key = e.getKey();
            if (key != null && !KNOWN_FRONT_KEYS.contains(key)) {
                d.extra.put(key, e.getValue());
            }
        }

        // ---- 正文 ----
        String body = doc.body == null ? "" : doc.body.trim();
        if (body.length() > MAX_CONTENT) {
            throw new IllegalArgumentException("SKILL.md 正文过长（" + body.length() + " 字符，上限 " + MAX_CONTENT
                    + "）：把详细资料放到 references/ 里按需读取");
        }
        if (!body.isEmpty()) {
            long lines = body.lines().count();
            if (lines > MAX_BODY_LINES_WARN) {
                warnings.add(label + "：SKILL.md 正文 " + lines + " 行，超过行业建议的 " + MAX_BODY_LINES_WARN
                        + " 行；建议把细节移到 references/ 按需读取");
            }
        }
        d.content = body;

        // ---- 随包文件校验 ----
        if (d.resources.size() > MAX_RESOURCES) {
            throw new IllegalArgumentException("随包文件过多（" + d.resources.size() + " 个，上限 " + MAX_RESOURCES + "）");
        }
        long total = 0;
        for (Map.Entry<String, byte[]> e : d.resources.entrySet()) {
            String rel = e.getKey();
            if (!safeResourcePath(rel)) {
                throw new IllegalArgumentException("随包文件路径不合法：" + rel);
            }
            byte[] bytes = e.getValue();
            if (bytes.length > MAX_RESOURCE_BYTES) {
                throw new IllegalArgumentException("随包文件过大：" + rel + "（单个上限 " + (MAX_RESOURCE_BYTES / 1024 / 1024) + " MB）");
            }
            total += bytes.length;
        }
        if (total > MAX_SKILL_BYTES) {
            throw new IllegalArgumentException("随包文件总大小超过 " + (MAX_SKILL_BYTES / 1024 / 1024) + " MB");
        }
        return d;
    }

    private List<Draft> parseJsonDrafts(String raw, List<String> warnings) throws Exception {
        JsonNode root = mapper.readTree(raw);
        List<JsonNode> nodes = new ArrayList<>();
        if (root == null) {
            return List.of();
        }
        if (root.isArray()) {
            root.forEach(nodes::add);
        } else if (root.isObject()) {
            JsonNode list = root.path("skills");
            if (list.isArray()) {
                list.forEach(nodes::add);
            } else {
                nodes.add(root);
            }
        }
        List<Draft> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (node == null || !node.isObject()) {
                continue;
            }
            String rawName = text(node.path("name").asText(""));
            String title = clean(node.path("title").asText(""), MAX_TITLE);
            String description = clean(node.path("description").asText(""), Integer.MAX_VALUE);
            String content = textRaw(node.hasNonNull("content")
                    ? node.path("content").asText("")
                    : node.path("body").asText(""));
            boolean enabled = node.path("enabled").asBoolean(true);
            if (rawName.isEmpty() && content.isEmpty()) {
                continue;
            }
            Draft d = new Draft();
            String norm = normalizeName(rawName);
            if (norm != null) {
                d.name = norm;
                if (title.isEmpty()) {
                    title = norm;
                }
            } else {
                if (title.isEmpty()) {
                    title = rawName;
                }
                d.name = slugFor(title, null);
            }
            if (title.isEmpty()) {
                title = d.name;
            }
            if (content.length() > MAX_CONTENT) {
                throw new IllegalArgumentException("技能「" + title + "」的正文过长（上限 " + MAX_CONTENT + " 字符）");
            }
            if (description.length() > MAX_DESC) {
                warnings.add(d.name + "：description 超过 " + MAX_DESC + " 个字符，已截断");
                description = description.substring(0, MAX_DESC).trim();
            }
            if (description.isEmpty()) {
                description = clean(firstParagraph(content), MAX_DESC);
            }
            if (description.isEmpty()) {
                description = title;
            }
            d.title = title;
            d.description = description;
            d.content = content;
            d.enabled = enabled;
            out.add(d);
        }
        return out;
    }

    // ==================== zip 技能包 ====================

    private static final class PackDoc {
        String label = "";
        String raw = "";
        String folderName = "";
        Map<String, byte[]> resources = new LinkedHashMap<>();
        boolean loose = false;
    }

    private static final class ZipRead {
        final List<PackDoc> docs = new ArrayList<>();
        final List<Draft> drafts = new ArrayList<>();
    }

    private void readZip(byte[] bytes, ZipRead out, List<String> warnings) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String path = entry.getName().replace('\\', '/');
                while (path.startsWith("./")) {
                    path = path.substring(2);
                }
                if (entry.isDirectory() || path.isEmpty()) {
                    zip.closeEntry();
                    continue;
                }
                String base = baseName(path);
                if (path.startsWith("__MACOSX/") || path.contains("/__MACOSX/")
                        || base.equals(".DS_Store") || base.startsWith(".")) {
                    zip.closeEntry();
                    continue;
                }
                if (!safeZipPath(path)) {
                    warnings.add("已跳过不安全的压缩包条目：" + path);
                    zip.closeEntry();
                    continue;
                }
                byte[] data;
                try {
                    data = readLimited(zip, MAX_ENTRY_BYTES);
                } catch (Exception e) {
                    warnings.add("已跳过过大的条目（上限 " + (MAX_ENTRY_BYTES / 1024 / 1024) + " MB）：" + path);
                    zip.closeEntry();
                    continue;
                }
                zip.closeEntry();
                total += data.length;
                if (total > MAX_IMPORT_BYTES) {
                    throw new IllegalArgumentException("压缩包解压后超过 " + (MAX_IMPORT_BYTES / 1024 / 1024) + " MB，太大了");
                }
                files.put(path, data);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("压缩包解析失败：" + e.getMessage());
        }
        if (files.isEmpty()) {
            throw new IllegalArgumentException("压缩包里没有文件");
        }

        List<String> roots = new ArrayList<>();
        for (String path : files.keySet()) {
            if (baseName(path).equalsIgnoreCase("SKILL.md")) {
                String dir = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : "";
                if (!roots.contains(dir)) {
                    roots.add(dir);
                }
            }
        }
        Set<String> used = new HashSet<>();
        if (!roots.isEmpty()) {
            // 标准技能包：每个 SKILL.md 所在目录是一条技能，同目录下其它文件都是它的随包文件
            for (String root : roots) {
                String prefix = root.isEmpty() ? "" : root + "/";
                String mdPath = null;
                Map<String, byte[]> res = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> e : files.entrySet()) {
                    String p = e.getKey();
                    if (!p.startsWith(prefix) || isUnderOtherRoot(p, root, roots)) {
                        continue;
                    }
                    String rel = p.substring(prefix.length());
                    if (rel.isEmpty()) {
                        continue;
                    }
                    if (!rel.contains("/") && rel.equalsIgnoreCase("SKILL.md")) {
                        mdPath = p;
                        used.add(p);
                        continue;
                    }
                    used.add(p);
                    if (hasHiddenSegment(rel) || rel.equalsIgnoreCase("SKILL.md")) {
                        continue;
                    }
                    res.put(rel, e.getValue());
                }
                if (mdPath == null) {
                    continue;
                }
                PackDoc pd = new PackDoc();
                pd.label = root.isEmpty() ? "SKILL.md" : root;
                pd.raw = new String(files.get(mdPath), StandardCharsets.UTF_8);
                pd.folderName = root.contains("/") ? root.substring(root.lastIndexOf('/') + 1) : root;
                pd.resources = res;
                pd.loose = false;
                out.docs.add(pd);
            }
            int stray = 0;
            for (String p : files.keySet()) {
                if (!used.contains(p)) {
                    stray++;
                }
            }
            if (stray > 0) {
                warnings.add("压缩包里还有 " + stray + " 个不在技能目录里的文件（例如仓库根的 README），已忽略");
            }
        } else {
            // 旧格式：没有 SKILL.md，按散装 md / txt / json 导入
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                String p = e.getKey();
                String base = baseName(p);
                String lower = base.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".json")) {
                    try {
                        out.drafts.addAll(parseJsonDrafts(new String(e.getValue(), StandardCharsets.UTF_8), warnings));
                    } catch (Exception ex) {
                        warnings.add("已跳过无法解析的 JSON：" + p);
                    }
                } else if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
                    PackDoc pd = new PackDoc();
                    pd.label = p;
                    pd.folderName = stripExt(base);
                    pd.raw = new String(e.getValue(), StandardCharsets.UTF_8);
                    pd.loose = true;
                    out.docs.add(pd);
                }
            }
        }
    }

    /** path 是否属于 root 下面的另一个技能目录（嵌套技能目录时避免把别人的文件算进来） */
    private static boolean isUnderOtherRoot(String path, String root, List<String> roots) {
        for (String r : roots) {
            if (r.equals(root) || r.isEmpty()) {
                continue;
            }
            if ((root.isEmpty() || r.startsWith(root + "/")) && path.startsWith(r + "/")) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readLimited(ZipInputStream zip, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = zip.read(buf)) >= 0) {
            if (out.size() + n > max) {
                throw new IOException("单个条目超过 " + (max / 1024 / 1024) + " MB");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void putZipEntry(ZipOutputStream zip, String path, byte[] data) throws IOException {
        ZipEntry entry = new ZipEntry(path);
        entry.setTime(System.currentTimeMillis());
        zip.putNextEntry(entry);
        zip.write(data);
        zip.closeEntry();
    }

    // ==================== 校验 / 命名 ====================

    private static String normalizeName(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT)
                .replace('_', '-').replaceAll("\\s+", "-");
        s = s.replaceAll("-{2,}", "-").replaceAll("^-+|-+$", "");
        if (s.isEmpty()) {
            return null;
        }
        if (s.length() > MAX_NAME) {
            s = trimTrailingHyphen(s.substring(0, MAX_NAME));
        }
        return NAME_RE.matcher(s).matches() ? s : null;
    }

    private static String trimTrailingHyphen(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '-') {
            end--;
        }
        return s.substring(0, end);
    }

    private static String asciiSlug(String text) {
        if (text == null) {
            return "";
        }
        String ascii = text.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (ascii.length() > MAX_NAME) {
            ascii = trimTrailingHyphen(ascii.substring(0, MAX_NAME));
        }
        return NAME_RE.matcher(ascii).matches() ? ascii : "";
    }

    private String slugFor(String title, String seedId) {
        String t = title == null ? "" : title.trim();
        if (!t.isEmpty()) {
            String norm = normalizeName(t);
            if (norm != null) {
                return ensureFreeName(norm);
            }
            String ascii = asciiSlug(t);
            if (!ascii.isEmpty()) {
                return ensureFreeName(ascii);
            }
        }
        String seed = seedId != null && seedId.matches("[a-z0-9]{4,24}")
                ? seedId.toLowerCase(Locale.ROOT) : newId();
        return ensureFreeName("skill-" + seed);
    }

    private String ensureFreeName(String name) {
        if (!nameTaken(name, null)) {
            return name;
        }
        return uniqueName(name);
    }

    private String uniqueName(String name) {
        for (int i = 2; i < 1000; i++) {
            String suffix = "-" + i;
            String stem = name.length() + suffix.length() > MAX_NAME
                    ? trimTrailingHyphen(name.substring(0, MAX_NAME - suffix.length())) : name;
            String candidate = stem + suffix;
            if (!nameTaken(candidate, null)) {
                return candidate;
            }
        }
        return "skill-" + newId();
    }

    private static String checkCompatibility(String raw) {
        String c = clean(raw, Integer.MAX_VALUE);
        if (c.length() > MAX_COMPATIBILITY) {
            throw new IllegalArgumentException("compatibility 不能超过 " + MAX_COMPATIBILITY + " 个字符");
        }
        return c;
    }

    private static void checkBodyLength(String content) {
        if (content != null && content.length() > MAX_CONTENT) {
            throw new IllegalArgumentException("正文过长（" + content.length() + " 字符，上限 " + MAX_CONTENT
                    + "）：把详细资料放到 references/ 里按需读取");
        }
    }

    private static List<String> parseTools(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof String s) {
            for (String t : s.trim().split("\\s+")) {
                if (!t.isEmpty() && !out.contains(t)) {
                    out.add(t);
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o == null) {
                    continue;
                }
                String t = String.valueOf(o).trim();
                if (!t.isEmpty() && !out.contains(t)) {
                    out.add(t);
                }
            }
        }
        return out;
    }

    private static Map<String, String> metaOf(Object value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    out.put(String.valueOf(e.getKey()).trim(), String.valueOf(e.getValue()).trim());
                }
            }
        }
        return out;
    }

    private static String deriveDescription(String body) {
        if (body == null) {
            return "";
        }
        boolean inFence = false;
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.startsWith("```") || t.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence || t.isEmpty() || t.startsWith("#") || t.startsWith("---") || t.startsWith("<!--")) {
                continue;
            }
            String d = t.replaceFirst("^(?:[-*+>]\\s+|\\d+[.)]\\s+)", "");
            d = d.replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1");
            d = d.replaceAll("[*_`]+", "").trim();
            if (!d.isEmpty()) {
                return d;
            }
        }
        return "";
    }

    private static String headingOf(String body) {
        if (body == null) {
            return "";
        }
        for (String line : body.split("\n")) {
            String t = line.trim();
            if (t.startsWith("# ")) {
                return t.substring(2).trim();
            }
        }
        return "";
    }

    private static String firstParagraph(String text) {
        if (text == null) {
            return "";
        }
        String t = text.trim();
        int i = t.indexOf("\n\n");
        return clean(i >= 0 ? t.substring(0, i) : t, 400);
    }

    // ==================== 查找 / 索引 ====================

    private Item locate(String query) {
        for (Item item : items) {
            if (item.id.equalsIgnoreCase(query) || item.name.equalsIgnoreCase(query)) {
                return item;
            }
        }
        for (Item item : items) {
            if (item.display().equalsIgnoreCase(query)) {
                return item;
            }
        }
        String q = query.toLowerCase(Locale.ROOT);
        for (Item item : items) {
            if (item.name.toLowerCase(Locale.ROOT).contains(q)
                    || item.display().toLowerCase(Locale.ROOT).contains(q)) {
                return item;
            }
        }
        return null;
    }

    private Item findAny(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String q = key.trim();
        for (Item item : items) {
            if (item.id.equals(q) || item.name.equals(q)) {
                return item;
            }
        }
        return locate(q);
    }

    private int findByNameIndex(String name) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).name.equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private int findById(String id, boolean ignoreCase) {
        for (int i = 0; i < items.size(); i++) {
            boolean hit = ignoreCase ? items.get(i).id.equalsIgnoreCase(id) : items.get(i).id.equals(id);
            if (hit) {
                return i;
            }
        }
        return -1;
    }

    private int indexById(String id) {
        return findById(id, false);
    }

    private boolean nameTaken(String name, String exceptId) {
        for (Item item : items) {
            if (item.name.equalsIgnoreCase(name) && !item.id.equals(exceptId)) {
                return true;
            }
        }
        return false;
    }

    private String names() {
        if (items.isEmpty()) {
            return "（空）";
        }
        List<String> list = new ArrayList<>();
        for (Item item : items) {
            list.add(item.name);
        }
        return String.join("、", list);
    }

    private void save() {
        try {
            Path parent = stateFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("version", 2);
            data.put("builtinVersion", BUILTIN_VERSION);
            List<Map<String, Object>> list = new ArrayList<>();
            for (Item item : items) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("id", item.id);
                e.put("name", item.name);
                e.put("enabled", item.enabled);
                e.put("builtin", item.builtin);
                list.add(e);
            }
            data.put("skills", list);
            Files.writeString(stateFile, mapper.writeValueAsString(data), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("技能库保存失败：" + e.getMessage());
        }
    }

    // ==================== 内置技能 ====================

    private record BuiltinDef(String name, String title, String description, String content) {
    }

    private static List<BuiltinDef> builtinDefs() {
        List<BuiltinDef> list = new ArrayList<>();
        list.add(new BuiltinDef("zip-archive", "压缩包处理",
                "查看、解压、读取压缩包里的文件，或把文件/文件夹打成 zip 压缩包",
                """
                处理 zip 压缩包的标准做法：
                1. 先 listArchive 看一眼压缩包里有哪些文件、各多大，别急着解压。
                2. 只需要看里面的某个说明/配置/日志时，用 readArchiveEntry 读那一个条目，不用整包解压。
                3. 用户要解压时，用 extractArchive 指定目标目录（一般放在工作区里的一个新文件夹，例如 extract/<压缩包名>）；不传目标目录时默认解压到压缩包同目录下的同名文件夹。
                4. 用户要打包时，用 createArchive：archivePath 写目标 .zip 路径，sources 写要打进去的文件或文件夹路径，多个用逗号分隔；文件夹会连同子目录一起打进去。
                5. 打完/解完把实际路径和条目数量告诉用户；如果压缩包是 rar/7z 等不支持的格式，如实说明只能处理 zip。
                """));
        list.add(new BuiltinDef("web-research", "资料调研",
                "遇到新消息、产品、教程、报错等不确定的信息，先联网搜索并打开原文核实，再带链接回答",
                """
                调研类问题的做法：
                1. 先用 webSearch 搜 2~3 个不同关键词，拿到候选结果。
                2. 摘要不够判断时，挑最相关的一两条用 fetchWebPage 打开读正文，别只靠搜索摘要。
                3. 回答里把来源链接一并给出；互相矛盾的信息要说明分歧，不要自己编。
                4. 最后用中文分点总结，先给结论再给依据。
                """));
        list.add(new BuiltinDef("workspace-file-ops", "工作区文件整理",
                "在工作区里找文件、批量查看、按目录整理，必要时打包归档",
                """
                文件整理的做法：
                1. 先用 listFiles 看目标目录，或用 searchFiles 按文件名关键字递归找。
                2. 要改文件内容前，先用 readFile 读原文，改完用 writeFile 写回完整内容。
                3. 整理完要把同一批文件归档时，用 createArchive 打成 zip，并在回复里给出压缩包路径和包含的文件清单。
                4. 删文件用 deleteFile 前先和用户确认；不要删系统目录里的东西。
                """));
        return list;
    }

    // ==================== 小工具 ====================

    private static final class Draft {
        String label = "";
        String name = "";
        String title = "";
        String description = "";
        String content = "";
        String license = "";
        String compatibility = "";
        List<String> allowedTools = new ArrayList<>();
        Map<String, String> metadata = new LinkedHashMap<>();
        Map<String, Object> extra = new LinkedHashMap<>();
        Map<String, byte[]> resources = new LinkedHashMap<>();
        boolean enabled = true;

        Draft copy() {
            Draft c = new Draft();
            c.label = label;
            c.name = name;
            c.title = title;
            c.description = description;
            c.content = content;
            c.license = license;
            c.compatibility = compatibility;
            c.allowedTools = new ArrayList<>(allowedTools);
            c.metadata = new LinkedHashMap<>(metadata);
            c.extra = new LinkedHashMap<>(extra);
            c.resources = new LinkedHashMap<>(resources);
            c.enabled = enabled;
            return c;
        }
    }

    private static final class Item {
        String id = "";
        String name = "";
        String title = "";
        String description = "";
        String content = "";
        String license = "";
        String compatibility = "";
        List<String> allowedTools = new ArrayList<>();
        Map<String, String> metadata = new LinkedHashMap<>();
        Map<String, Object> extra = new LinkedHashMap<>();
        List<Resource> resources = new ArrayList<>();
        boolean enabled = true;
        boolean builtin = false;

        String display() {
            return title == null || title.isBlank() ? name : title;
        }

        Skill toSkill() {
            return new Skill(id, name, display(),
                    description == null ? "" : description,
                    content == null ? "" : content,
                    license == null ? "" : license,
                    compatibility == null ? "" : compatibility,
                    List.copyOf(allowedTools),
                    Collections.unmodifiableMap(new LinkedHashMap<>(metadata)),
                    List.copyOf(resources), enabled, builtin);
        }
    }

    private static byte[] decodeBase64(String raw) {
        String data = raw.replaceFirst("(?i)^data:[^,]*base64,", "").replaceAll("\\s+", "");
        try {
            return Base64.getMimeDecoder().decode(data);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("base64 内容不合法：" + e.getMessage());
        }
    }

    private static boolean safeZipPath(String path) {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.matches("^[A-Za-z]:.*")) {
            return false;
        }
        for (String seg : path.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static boolean safeResourcePath(String rel) {
        if (rel == null) {
            return false;
        }
        String p = rel.replace('\\', '/').trim();
        if (p.isEmpty() || p.startsWith("/") || p.matches("^[A-Za-z]:.*")) {
            return false;
        }
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.startsWith(".")) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasHiddenSegment(String rel) {
        if (rel == null) {
            return true;
        }
        for (String seg : rel.replace('\\', '/').split("/")) {
            if (seg.startsWith(".")) {
                return true;
            }
        }
        return false;
    }

    private static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    private static String stripExt(String filename) {
        String name = text(filename).replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int dot = name.lastIndexOf('.');
        return (dot > 0 ? name.substring(0, dot) : name).replaceAll("[-_]+", " ").trim();
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static boolean isBinary(byte[] bytes) {
        int n = Math.min(bytes.length, 8192);
        for (int i = 0; i < n; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String humanSize(long size) {
        if (size < 1024) {
            return size + " B";
        }
        if (size < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", size / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", size / 1024.0 / 1024.0);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String sval(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String textRaw(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String clean(String value, int max) {
        String s = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String v = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(v) || "1".equals(v) || "yes".equals(v)) {
                return true;
            }
            if ("false".equals(v) || "0".equals(v) || "no".equals(v)) {
                return false;
            }
        }
        return fallback;
    }
}
