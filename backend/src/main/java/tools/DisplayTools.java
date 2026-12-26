package tools;

import com.example.ai_pet_demo.Service.WorkspaceService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 页面展示工具：让清月把本地图片或文件直接打开给用户看。
 *
 * 只放行图片 / 常见文本 / PDF，避免把可执行文件或系统二进制塞进页面；
 * 对应内容由 OpenFileController 的 GET /ai/open?path= 提供，前端收到 SSE open 事件后渲染卡片和预览窗。
 */
@Component
public class DisplayTools {

    private static final Set<String> IMAGE_EXT = Set.of(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "ico", "avif");
    private static final Set<String> TEXT_EXT = Set.of(
            "txt", "md", "markdown", "json", "jsonl", "js", "mjs", "cjs", "ts", "tsx", "jsx",
            "html", "htm", "css", "scss", "less", "xml", "yaml", "yml", "ini", "cfg", "conf",
            "log", "csv", "tsv", "py", "java", "c", "cpp", "h", "hpp", "cs", "go", "rs",
            "php", "rb", "sh", "bat", "cmd", "ps1", "sql", "toml", "properties", "gitignore",
            "env", "srt", "ass", "vtt", "pyw");
    private static final Set<String> PDF_EXT = Set.of("pdf");

    private static final long IMAGE_MAX = 40L * 1024 * 1024;
    private static final long TEXT_MAX = 2L * 1024 * 1024;

    private final WorkspaceService workspace;

    public DisplayTools(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    /** 把本地图片或文件直接在页面上打开给用户查看 */
    @Tool(name = "openFile", description = "把本地图片或文件直接在页面上打开给用户看。出图完成、导出文件、或用户说「打开/给我看/看看这张图」时调用，传真实绝对路径，不要只把路径文字发给用户。支持 png/jpg/jpeg/gif/webp/bmp/svg/avif 图片、常见文本与代码文件、pdf；不支持的格式请改用 readFile 读取内容。")
    public String openFile(
            @ToolParam(required = true, description = "要打开的本地文件绝对路径，例如 C:\\Users\\...\\out.png；相对路径按工作区解析") String path,
            @ToolParam(required = false, description = "预览窗口标题，可留空") String title) {
        try {
            Path file = resolve(path);
            String error = validate(file);
            if (error != null) {
                return error;
            }
            Map<String, Object> payload = describe(path, title);
            return "已在页面上打开给用户查看：" + payload.get("name")
                    + "（" + payload.get("kind") + "，"
                    + String.format(Locale.ROOT, "%.1f", (double) Files.size(file) / 1024) + " KB）";
        } catch (Exception e) {
            return "打开失败：" + e.getMessage();
        }
    }

    /** 解析路径：绝对路径照常用，相对路径按当前工作区 */
    public Path resolve(String raw) {
        String value = raw == null ? "" : raw.trim().replace("\"", "");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("请给出要打开的文件路径");
        }
        Path path = Path.of(value);
        if (!path.isAbsolute()) {
            path = workspace.resolve(value);
        }
        return path.toAbsolutePath().normalize();
    }

    /** 校验文件能否在页面展示，返回 null 表示可以 */
    public static String validate(Path file) {
        if (!Files.isRegularFile(file)) {
            return "打不开：文件不存在或不是文件：" + file;
        }
        String kind = kind(file);
        if (kind.isEmpty()) {
            return "打不开：暂不支持这种文件格式（支持图片、常见文本/代码和 pdf）：" + file.getFileName();
        }
        try {
            long size = Files.size(file);
            long max = "text".equals(kind) ? TEXT_MAX : IMAGE_MAX;
            if (size > max) {
                return "打不开：文件超过 " + (max / 1024 / 1024) + " MB 上限：" + file.getFileName();
            }
        } catch (IOException e) {
            return "打不开：读不到文件大小：" + e.getMessage();
        }
        return null;
    }

    /** 生成 SSE open 事件的数据 */
    public Map<String, Object> describe(String rawPath, String title) throws IOException {
        Path file = resolve(rawPath);
        String error = validate(file);
        if (error != null) {
            throw new IllegalArgumentException(error);
        }
        String name = file.getFileName() == null ? file.toString() : file.getFileName().toString();
        String url = "/ai/open?path=" + URLEncoder.encode(file.toString(), StandardCharsets.UTF_8);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("path", file.toString());
        data.put("name", name);
        data.put("kind", kind(file));
        data.put("size", Files.size(file));
        data.put("url", url);
        data.put("title", title == null || title.isBlank() ? name : title.trim());
        return data;
    }

    public static String kind(Path file) {
        String ext = ext(file);
        if (IMAGE_EXT.contains(ext)) return "image";
        if (PDF_EXT.contains(ext)) return "pdf";
        if (TEXT_EXT.contains(ext)) return "text";
        return "";
    }

    /** 统一按 text/plain 返回文本，避免 html/js 被浏览器当页面执行 */
    public static String mime(Path file) {
        String kind = kind(file);
        if ("pdf".equals(kind)) return "application/pdf";
        if ("text".equals(kind)) return "text/plain;charset=UTF-8";
        return switch (ext(file)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "svg" -> "image/svg+xml";
            case "ico" -> "image/x-icon";
            case "avif" -> "image/avif";
            default -> "application/octet-stream";
        };
    }

    private static String ext(Path file) {
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }
}
