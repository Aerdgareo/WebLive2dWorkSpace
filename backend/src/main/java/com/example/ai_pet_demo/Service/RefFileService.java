package com.example.ai_pet_demo.Service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 引用文件：用户通过拖入、选择或 @"绝对路径" 引用的任意类型文件。
 *
 * 和文档库（DocumentService）的区别：文档库只收 txt / md / 常见代码 / docx，可在页面里编辑；
 * 引用文件不限扩展名，统一复制一份到 ~/.qingyue/refs 下，发给模型时：
 * - 文本类（按扩展名或内容探测像文本）：直接附上前若干字内容，超出截断；
 * - 其他（二进制 / 图片 / 未知）：只附文件名、类型、大小和原路径，模型需要时可用文件工具按路径读取。
 */
@Service
public class RefFileService {

    /** 列表里一个引用文件，id 就是落盘后的文件名 */
    public record RefInfo(String id, String name, String type, long size, String kind, String path) {
    }

    /** 随对话请求带上来的引用：id 用来读内容，path 是用户机器上的原始路径（拖入的文件可能为空） */
    public record RefRequest(String id, String name, String path) {
    }

    private static final Logger log = LoggerFactory.getLogger(RefFileService.class);

    private static final long MAX_SIZE = 20L * 1024 * 1024;
    private static final int ATTACH_PER_REF = 12000;
    private static final int ATTACH_TOTAL = 24000;

    private static final Set<String> IMAGE_TYPES = Set.of("png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "ico");
    private static final Set<String> TEXT_TYPES = Set.of(
            "txt", "md", "markdown", "json", "csv", "tsv", "log", "yml", "yaml", "xml",
            "html", "htm", "css", "scss", "less", "js", "mjs", "jsx", "ts", "tsx", "vue",
            "java", "py", "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "swift", "kt", "kts",
            "sql", "ini", "cfg", "conf", "properties", "sh", "bat", "cmd", "ps1", "gradle", "toml",
            "dev", "gitignore", "env", "srt", "tex", "dart", "lua", "r", "m");

    private final Path dir;

    public RefFileService(@Value("${ai.refs.dir:}") String dirConfig) {
        String path = dirConfig == null || dirConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "refs").toString()
                : dirConfig;
        this.dir = Path.of(path).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.warn("引用文件目录创建失败：{}", e.getMessage());
        }
    }

    // ==================== 对外接口 ====================

    /** 页面上拖入 / 选择的任意文件 */
    public RefInfo save(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("没有选到文件");
        }
        String name = sanitize(file.getOriginalFilename());
        if (file.getSize() > MAX_SIZE) {
            throw new IllegalArgumentException("文件不能超过 20MB");
        }
        Path target = resolve(name);
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return info(target, target.toAbsolutePath().toString());
    }

    /** 通过用户输入的 @"绝对路径" 引用本机文件：复制进引用目录，并保留原始路径给模型 */
    public RefInfo importPath(String rawPath) throws IOException {
        String raw = rawPath == null ? "" : rawPath.trim();
        if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            raw = raw.substring(1, raw.length() - 1).trim();
        }
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("文件路径不能为空");
        }
        Path source;
        try {
            source = Path.of(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new IllegalArgumentException("路径不合法：" + raw);
        }
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("找不到这个文件：" + raw);
        }
        long size = Files.size(source);
        if (size > MAX_SIZE) {
            throw new IllegalArgumentException("文件不能超过 20MB");
        }
        String name = sanitize(source.getFileName().toString());
        Path target = resolve(name);
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        return info(target, source.toString());
    }

    public Path resolveExisting(String id) throws IOException {
        Path file = resolve(sanitize(id));
        if (!Files.isRegularFile(file)) {
            throw new NoSuchFileException(id);
        }
        return file;
    }

    public String contentType(Path file) {
        String type = typeOf(file.getFileName().toString());
        return switch (type) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            case "svg" -> "image/svg+xml";
            case "ico" -> "image/x-icon";
            case "pdf" -> "application/pdf";
            case "json" -> "application/json";
            case "html", "htm" -> "text/html";
            case "css" -> "text/css";
            case "js" -> "text/javascript";
            case "xml" -> "application/xml";
            case "zip" -> "application/zip";
            default -> TEXT_TYPES.contains(type) ? "text/plain; charset=UTF-8" : "application/octet-stream";
        };
    }

    /**
     * 把引用的文件内容拼进这一轮提问：
     * - 文本文件附内容（单份最多 12000 字，总量 24000 字），并注明原始路径；
     * - 二进制 / 图片只附元信息与路径，减少无意义 token。
     */
    public String attachContext(List<RefRequest> refs) {
        if (refs == null || refs.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        int budget = ATTACH_TOTAL;
        for (RefRequest ref : refs) {
            if (ref == null || budget <= 0) {
                continue;
            }
            String name = (ref.name() == null || ref.name().isBlank())
                    ? sanitize(ref.id() == null ? "" : ref.id()) : sanitize(ref.name());
            String path = ref.path() == null ? "" : ref.path().trim();
            Path file = null;
            if (ref.id() != null && !ref.id().isBlank()) {
                try {
                    file = resolveExisting(ref.id());
                } catch (Exception e) {
                    log.debug("引用文件定位失败 {}：{}", ref.id(), e.getMessage());
                }
            }
            String type = typeOf(name);
            if (file == null) {
                text.append("\n\n【引用文件：").append(name).append("】")
                        .append(path.isEmpty() ? "" : "（路径：" + path + "）")
                        .append("（暂时读不到内容）");
                continue;
            }
            String kind = kindOf(file, type);
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                size = 0;
            }
            String where = path.isEmpty() ? file.toAbsolutePath().toString() : path;
            if ("text".equals(kind)) {
                try {
                    String content = readText(file);
                    int limit = Math.min(ATTACH_PER_REF, budget);
                    boolean cut = content.length() > limit;
                    String piece = cut ? content.substring(0, limit) : content;
                    text.append("\n\n【引用文件：").append(name).append("（路径：").append(where).append("）】\n")
                            .append(piece);
                    if (cut) {
                        text.append("\n……（后面还有内容，需要时用 readFile 读原文件：").append(where).append("）");
                    }
                    budget -= Math.min(content.length(), limit);
                } catch (Exception e) {
                    text.append("\n\n【引用文件：").append(name).append("（路径：").append(where)
                            .append("）】读取失败：").append(e.getMessage());
                }
            } else if ("image".equals(kind)) {
                text.append("\n\n【引用图片：").append(name).append("（路径：").append(where)
                        .append("，").append(humanSize(size)).append("）】")
                        .append("这是用户引用的图片文件，如需细看可用文件工具确认，或请用户把图片直接发到对话里。");
            } else {
                text.append("\n\n【引用文件：").append(name).append("（路径：").append(where)
                        .append("，类型 .").append(type.isEmpty() ? "未知" : type)
                        .append("，").append(humanSize(size)).append("）】")
                        .append("这是二进制或非文本文件，正文无法直接展开；需要更多信息时可用文件工具按路径读取，或向用户确认。");
            }
        }
        return text.toString();
    }

    // ==================== 内部工具 ====================

    private RefInfo info(Path file, String sourcePath) {
        String name = file.getFileName().toString();
        String type = typeOf(name);
        try {
            long size = Files.size(file);
            return new RefInfo(name, name, type, size, kindOf(file, type), sourcePath);
        } catch (IOException e) {
            return null;
        }
    }

    private static String kindOf(Path file, String type) {
        if (IMAGE_TYPES.contains(type)) {
            return "image";
        }
        if (TEXT_TYPES.contains(type) || looksLikeText(file)) {
            return "text";
        }
        return "binary";
    }

    /** 粗略判断是不是文本：前 4KB 里没有 NUL，且控制字符占比很低 */
    private static boolean looksLikeText(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = in.readNBytes(4096);
            if (buf.length == 0) {
                return true;
            }
            int bad = 0;
            for (byte b : buf) {
                int v = b & 0xFF;
                if (v == 0) {
                    return false;
                }
                if (v < 7 || (v > 13 && v < 32) || v == 0x7F) {
                    bad++;
                }
            }
            return bad * 100 < buf.length * 2;
        } catch (IOException e) {
            return false;
        }
    }

    private static String readText(Path file) throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(Locale.ROOT, "%.1f KB", kb);
        }
        return String.format(Locale.ROOT, "%.1f MB", kb / 1024.0);
    }

    private Path resolve(String name) {
        Path file = dir.resolve(name).normalize();
        if (!dir.equals(file.getParent())) {
            throw new IllegalArgumentException("文件名不合法");
        }
        return file;
    }

    private static String sanitize(String raw) {
        String name = raw == null ? "" : raw.replaceAll("^.*[\\\\/]", "").trim();
        name = name.replaceAll("[\\p{Cntrl}]", "");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        if (name.length() > 120) {
            throw new IllegalArgumentException("文件名太长了，最多 120 个字符");
        }
        return name;
    }

    private static String typeOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 给控制器展示用的摘要，避免 Map.of 参数过多 */
    public static Map<String, Object> toMap(RefInfo info) {
        return Map.of(
                "id", info.id(),
                "name", info.name(),
                "type", info.type(),
                "size", info.size(),
                "kind", info.kind(),
                "path", info.path() == null ? "" : info.path());
    }
}
