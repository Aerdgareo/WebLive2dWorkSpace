package com.example.ai_pet_demo.Service;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Stream;

/**
 * 文档库：上传上来的文件都放在用户目录的 .qingyue/documents 下。
 *
 * - 纯文本类（txt / md / json / csv / 代码）按 UTF-8 读写，页面里能直接编辑
 * - Word（docx）用 POI 取段落文字来编辑；保存时按行重新生成段落，复杂排版会丢
 * - 文件名就是文档 id，所有路径都限制在文档目录里，防止 ../ 跳出去
 */
@Service
public class DocumentService {

    /** 列表里一项文档 */
    public record DocumentInfo(String id, String name, String type, long size, long updatedAt, boolean editable) {
    }

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    private static final long MAX_SIZE = 5L * 1024 * 1024;
    private static final int ATTACH_PER_DOC = 12000;
    private static final int ATTACH_TOTAL = 24000;

    private static final Set<String> TEXT_TYPES = Set.of(
            "txt", "md", "markdown", "json", "csv", "log", "yml", "yaml", "xml",
            "html", "css", "js", "ts", "java", "py", "sql", "ini", "properties", "sh", "bat");
    private static final String DOCX = "docx";

    private final Path dir;

    public DocumentService(@Value("${ai.docs.dir:}") String dirConfig) {
        String path = dirConfig == null || dirConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "documents").toString()
                : dirConfig;
        this.dir = Path.of(path).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.warn("文档目录创建失败：{}", e.getMessage());
        }
    }

    // ==================== 对外接口 ====================

    public List<DocumentInfo> list() {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            List<DocumentInfo> result = new ArrayList<>();
            stream.filter(Files::isRegularFile).map(this::info).filter(Objects::nonNull).forEach(result::add);
            result.sort(Comparator.comparingLong(DocumentInfo::updatedAt).reversed());
            return result;
        } catch (IOException e) {
            log.warn("文档列表读取失败：{}", e.getMessage());
            return List.of();
        }
    }

    public DocumentInfo save(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("没有选到文件");
        }
        String name = sanitize(file.getOriginalFilename());
        requireSupported(name);
        if (file.getSize() > MAX_SIZE) {
            throw new IllegalArgumentException("文件不能超过 5MB");
        }
        Path target = resolve(name);
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return info(target);
    }

    public String read(String id) throws IOException {
        Path file = resolveExisting(id);
        return DOCX.equals(typeOf(id)) ? readDocx(file) : readText(file);
    }

    public DocumentInfo write(String id, String content) throws IOException {
        Path file = resolveExisting(id);
        String text = content == null ? "" : content;
        if (DOCX.equals(typeOf(id))) {
            writeDocx(file, text);
        } else {
            Files.writeString(file, text, StandardCharsets.UTF_8);
        }
        return info(file);
    }

    /** 新建文档；同名已存在时直接覆盖，方便清月替用户重写整份文件 */
    public DocumentInfo create(String name, String content) throws IOException {
        String safe = sanitize(name);
        requireSupported(safe);
        Path target = resolve(safe);
        String text = content == null ? "" : content;
        if (DOCX.equals(typeOf(safe))) {
            writeDocx(target, text);
        } else {
            Files.writeString(target, text, StandardCharsets.UTF_8);
        }
        return info(target);
    }

    public DocumentInfo rename(String id, String newName) throws IOException {
        Path source = resolveExisting(id);
        String target = sanitize(newName);
        if (!target.contains(".")) {
            target = target + "." + typeOf(id);
        }
        requireSupported(target);
        Path dest = resolve(target);
        if (Files.exists(dest) && !dest.equals(source)) {
            throw new IllegalArgumentException("已经有同名文档了");
        }
        Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
        return info(dest);
    }

    public void delete(String id) throws IOException {
        Files.deleteIfExists(resolveExisting(id));
    }

    /**
     * 把附件内容拼进这一轮提问：每份最多 12000 字，总共不超过 24000 字。
     * 读不到的文件跳过，不影响对话本身。
     */
    public String attachContext(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder();
        int budget = ATTACH_TOTAL;
        for (String id : ids) {
            if (budget <= 0) {
                break;
            }
            try {
                String content = read(id);
                int limit = Math.min(ATTACH_PER_DOC, budget);
                boolean cut = content.length() > limit;
                String piece = cut ? content.substring(0, limit) : content;
                text.append("\n\n【附件：").append(id).append("】\n").append(piece);
                if (cut) {
                    text.append("\n……（后面还有内容，需要时用 readDocument 工具读全文）");
                }
                budget -= Math.min(content.length(), limit);
            } catch (Exception e) {
                log.debug("附件读取失败 {}：{}", id, e.getMessage());
            }
        }
        return text.toString();
    }

    // ==================== 读写细节 ====================

    private String readText(Path file) throws IOException {
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        // 有些编辑器写出的 UTF-8 带 BOM，页面上会显示成一个怪字符
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    private String readDocx(Path file) throws IOException {
        StringBuilder text = new StringBuilder();
        try (InputStream in = Files.newInputStream(file);
             XWPFDocument doc = new XWPFDocument(in)) {
            for (XWPFParagraph paragraph : doc.getParagraphs()) {
                text.append(paragraph.getText()).append('\n');
            }
            for (XWPFTable table : doc.getTables()) {
                for (XWPFTableRow row : table.getRows()) {
                    StringJoiner joiner = new StringJoiner(" | ");
                    for (XWPFTableCell cell : row.getTableCells()) {
                        joiner.add(cell.getText().trim());
                    }
                    text.append(joiner).append('\n');
                }
            }
        }
        return text.toString();
    }

    /** 按行重新生成段落：页面里编辑 Word 只保证文字正确，样式会被简化 */
    private void writeDocx(Path file, String content) throws IOException {
        try (XWPFDocument doc = new XWPFDocument();
             OutputStream out = Files.newOutputStream(file)) {
            for (String line : content.split("\n", -1)) {
                doc.createParagraph().createRun().setText(line);
            }
            doc.write(out);
        }
    }

    // ==================== 路径与校验 ====================

    private DocumentInfo info(Path file) {
        String name = file.getFileName().toString();
        String type = typeOf(name);
        if (!TEXT_TYPES.contains(type) && !DOCX.equals(type)) {
            return null;
        }
        try {
            return new DocumentInfo(name, name, type, Files.size(file),
                    Files.getLastModifiedTime(file).toMillis(), true);
        } catch (IOException e) {
            return null;
        }
    }

    private Path resolveExisting(String id) throws IOException {
        Path file = resolve(sanitize(id));
        if (!Files.isRegularFile(file)) {
            throw new java.nio.file.NoSuchFileException(id);
        }
        return file;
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
        if (name.length() > 80) {
            throw new IllegalArgumentException("文件名太长了，最多 80 个字符");
        }
        return name;
    }

    private static void requireSupported(String name) {
        String type = typeOf(name);
        if (!TEXT_TYPES.contains(type) && !DOCX.equals(type)) {
            throw new IllegalArgumentException(
                    "暂不支持 ." + type + " 文件，支持 txt / md / json / csv / 常见代码文件 / docx");
        }
    }

    private static String typeOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
