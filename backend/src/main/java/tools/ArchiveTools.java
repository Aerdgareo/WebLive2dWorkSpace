package tools;

import com.example.ai_pet_demo.Service.WorkspaceService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * 压缩包工具：让 AI 能查看、读取、解压和创建 zip 压缩包。
 *
 * 路径规则和文件工具一致：相对路径按工作区解析，绝对路径照常用；
 * 解压和创建只允许落在工作区、D:/data、D:/work 里，防止被诱导写系统目录。
 */
@Component
public class ArchiveTools {

    /** 一次最多列多少个条目 */
    private static final int MAX_ENTRIES = 400;
    /** 解压时最多解多少个条目、总解压大小上限（防止压缩炸弹） */
    private static final int MAX_EXTRACT_ENTRIES = 5000;
    private static final long MAX_EXTRACT_BYTES = 500L * 1024 * 1024;
    /** 读取压缩包内文本时的上限 */
    private static final long MAX_READ_BYTES = 512L * 1024;

    private final WorkspaceService workspace;

    public ArchiveTools(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    @Tool(description = "查看 zip 压缩包里有哪些文件和文件夹，返回每个条目的名称、大小（不解压）")
    public String listArchive(
            @ToolParam(description = "压缩包路径，例如 D:/data/backup.zip；相对路径按工作区算") String archivePath
    ) {
        Path file = workspace.resolve(archivePath);
        String bad = checkArchive(file, archivePath);
        if (bad != null) {
            return bad;
        }
        try (ZipFile zip = openZip(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            StringBuilder sb = new StringBuilder();
            int count = 0;
            boolean truncated = false;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (count >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                count++;
                sb.append("  ").append(entry.isDirectory() ? "[文件夹] " : "[文件] ")
                        .append(entry.getName());
                if (!entry.isDirectory()) {
                    sb.append("  (").append(entry.getSize() < 0 ? "大小未知" : humanSize(entry.getSize())).append(")");
                }
                sb.append("\n");
            }
            if (count == 0) {
                return "压缩包 " + archivePath + " 是空的，里面没有任何条目。";
            }
            StringBuilder result = new StringBuilder();
            result.append("压缩包 ").append(archivePath).append(" 里共有 ").append(count).append(" 个条目：\n");
            result.append(sb);
            if (truncated) {
                result.append("（条目太多，只显示前 ").append(MAX_ENTRIES).append(" 个）\n");
            }
            result.append("需要看某个文本条目的内容可以用 readArchiveEntry，需要解压用 extractArchive。");
            return result.toString();
        } catch (Exception e) {
            return "查看压缩包失败：" + e.getMessage();
        }
    }

    @Tool(description = "读取 zip 压缩包里某个文本文件的内容（适合查看里面的说明、配置、日志、代码等）")
    public String readArchiveEntry(
            @ToolParam(description = "压缩包路径，例如 D:/data/backup.zip；相对路径按工作区算") String archivePath,
            @ToolParam(description = "压缩包里的条目名称，先用 listArchive 查准确名称") String entryName
    ) {
        Path file = workspace.resolve(archivePath);
        String bad = checkArchive(file, archivePath);
        if (bad != null) {
            return bad;
        }
        if (entryName == null || entryName.isBlank()) {
            return "错误：请提供要读取的条目名称，可以先用 listArchive 查看。";
        }
        String wanted = entryName.trim().replace('\\', '/');
        try (ZipFile zip = openZip(file)) {
            ZipEntry entry = zip.getEntry(wanted);
            if (entry == null) {
                // 有些压缩包里条目带目录前缀，退一步按结尾匹配
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry cand = entries.nextElement();
                    if (!cand.isDirectory() && cand.getName().replace('\\', '/').endsWith(wanted)) {
                        entry = cand;
                        break;
                    }
                }
            }
            if (entry == null || entry.isDirectory()) {
                return "错误：压缩包里没有这个文件 — " + entryName;
            }
            if (entry.getSize() > MAX_READ_BYTES) {
                return "错误：这个条目太大（超过 512KB），先用 extractArchive 解压出来再处理。";
            }
            try (InputStream in = zip.getInputStream(entry)) {
                byte[] bytes = in.readNBytes((int) MAX_READ_BYTES + 1);
                if (bytes.length > MAX_READ_BYTES) {
                    return "错误：这个条目太大（超过 512KB），先用 extractArchive 解压出来再处理。";
                }
                String text = decodeText(bytes);
                return "压缩包条目 " + entry.getName() + " 的内容如下：\n" + text;
            }
        } catch (Exception e) {
            return "读取压缩包条目失败：" + e.getMessage();
        }
    }

    @Tool(description = "把 zip 压缩包解压到指定目录；不传目标目录时解压到压缩包同目录下的同名文件夹")
    public String extractArchive(
            @ToolParam(description = "压缩包路径，例如 D:/data/backup.zip；相对路径按工作区算") String archivePath,
            @ToolParam(description = "解压目标目录，例如 D:/data/backup；留空则解压到压缩包同目录的同名文件夹", required = false) String targetDir
    ) {
        Path file = workspace.resolve(archivePath);
        String bad = checkArchive(file, archivePath);
        if (bad != null) {
            return bad;
        }
        Path target;
        if (targetDir == null || targetDir.isBlank()) {
            String fileName = file.getFileName() == null ? "archive" : file.getFileName().toString();
            String base = fileName.replaceFirst("(?i)\\.zip$", "");
            if (base.isBlank()) {
                base = "archive";
            }
            target = (file.getParent() == null ? workspace.root() : file.getParent()).resolve(base);
        } else {
            target = workspace.resolve(targetDir);
        }
        if (!writable(target)) {
            return "错误：只允许解压到工作区（" + workspace.currentPath() + "）、D:/data 和 D:/work 目录。";
        }
        Path root = target.toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            return "创建解压目录失败：" + e.getMessage();
        }
        int files = 0;
        int dirs = 0;
        long total = 0;
        try (ZipFile zip = openZip(file)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (files + dirs >= MAX_EXTRACT_ENTRIES) {
                    return "错误：压缩包条目超过 " + MAX_EXTRACT_ENTRIES + " 个，为了安全先解压到这里停下了（已解压 " + files + " 个文件）。";
                }
                Path out = root.resolve(entry.getName().replace('\\', '/')).normalize();
                // 防止 ../ 或绝对路径把文件写到解压目录外面
                if (!out.startsWith(root)) {
                    return "错误：压缩包里有不安全的路径（" + entry.getName() + "），已停止解压。";
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                    dirs++;
                    continue;
                }
                long size = entry.getSize();
                if (size > 0) {
                    total += size;
                }
                if (total > MAX_EXTRACT_BYTES) {
                    return "错误：解压后总大小超过 " + humanSize(MAX_EXTRACT_BYTES) + "，为了安全已停止（已解压 " + files + " 个文件）。";
                }
                Path parent = out.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
                }
                files++;
            }
        } catch (Exception e) {
            return "解压失败：" + e.getMessage();
        }
        return "已把 " + archivePath + " 解压到 " + target + "：共 " + files + " 个文件、" + dirs + " 个文件夹。";
    }

    @Tool(description = "创建一个 zip 压缩包：把指定的一个或多个文件/文件夹打进去；文件夹会连同子目录一起打包")
    public String createArchive(
            @ToolParam(description = "要生成的 zip 路径，例如 D:/data/backup.zip；相对路径按工作区算") String archivePath,
            @ToolParam(description = "要打包的文件或文件夹路径，多个用英文逗号分隔，例如 D:/data/a.txt,D:/data/notes；相对路径按工作区算") String sources
    ) {
        Path out = workspace.resolve(archivePath);
        if (!out.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            out = out.resolveSibling(out.getFileName() + ".zip");
        }
        out = out.toAbsolutePath().normalize();
        if (!writable(out)) {
            return "错误：只允许在工作区（" + workspace.currentPath() + "）、D:/data 和 D:/work 目录里创建压缩包。";
        }
        if (sources == null || sources.isBlank()) {
            return "错误：请提供要打包的文件或文件夹路径。";
        }
        List<Path> inputs = new ArrayList<>();
        String[] parts = sources.split("[,，;；\\n]");
        for (String part : parts) {
            String raw = part.trim();
            if (raw.isEmpty()) {
                continue;
            }
            Path path = workspace.resolve(raw);
            if (!Files.exists(path)) {
                return "错误：要打包的路径不存在 — " + raw;
            }
            if (path.toAbsolutePath().normalize().equals(out)) {
                continue;
            }
            inputs.add(path);
        }
        if (inputs.isEmpty()) {
            return "错误：没有可打包的文件或文件夹。";
        }
        try {
            Path parent = out.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            int files = 0;
            long total = 0;
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out), StandardCharsets.UTF_8)) {
                for (Path input : inputs) {
                    if (Files.isDirectory(input)) {
                        String base = input.getFileName() == null ? "folder" : input.getFileName().toString();
                        try (Stream<Path> walk = Files.walk(input)) {
                            List<Path> paths = walk.sorted().toList();
                            for (Path path : paths) {
                                Path norm = path.toAbsolutePath().normalize();
                                if (norm.equals(out)) {
                                    continue;
                                }
                                String rel = base + "/" + input.relativize(path).toString().replace('\\', '/');
                                if (rel.endsWith("/")) {
                                    rel = rel.substring(0, rel.length() - 1);
                                }
                                if (rel.isEmpty()) {
                                    continue;
                                }
                                if (Files.isDirectory(path)) {
                                    if (!rel.endsWith("/")) {
                                        rel = rel + "/";
                                    }
                                    zos.putNextEntry(new ZipEntry(rel));
                                    zos.closeEntry();
                                } else {
                                    addFile(zos, path, rel);
                                    files++;
                                    total += Files.size(path);
                                }
                            }
                        }
                    } else {
                        addFile(zos, input, input.getFileName().toString());
                        files++;
                        total += Files.size(input);
                    }
                }
            }
            return "压缩包创建成功：" + out + "（共 " + files + " 个文件，原始大小 " + humanSize(total) + "）";
        } catch (Exception e) {
            return "创建压缩包失败：" + e.getMessage();
        }
    }

    // ==================== 内部实现 ====================

    private static void addFile(ZipOutputStream zos, Path file, String entryName) throws IOException {
        zos.putNextEntry(new ZipEntry(entryName.replace('\\', '/')));
        Files.copy(file, zos);
        zos.closeEntry();
    }

    private String checkArchive(Path file, String shown) {
        if (!Files.exists(file)) {
            return "错误：压缩包不存在 — " + shown;
        }
        if (Files.isDirectory(file)) {
            return "错误：这是一个文件夹，不是压缩包 — " + shown;
        }
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".zip")) {
            return "错误：目前只支持 zip 压缩包（" + shown + " 不是 .zip 文件）。";
        }
        return null;
    }

    /** 打开 zip：先按 UTF-8 读，中文文件名乱码或直接报头错误时改用 GBK（Windows 压缩工具常见） */
    private static ZipFile openZip(Path file) throws IOException {
        try {
            ZipFile utf8 = new ZipFile(file.toFile(), StandardCharsets.UTF_8);
            boolean garbled = false;
            Enumeration<? extends ZipEntry> entries = utf8.entries();
            while (entries.hasMoreElements()) {
                if (entries.nextElement().getName().indexOf('\uFFFD') >= 0) {
                    garbled = true;
                    break;
                }
            }
            if (!garbled) {
                return utf8;
            }
            utf8.close();
        } catch (Exception ignored) {
            // UTF-8 解析失败，下面按 GBK 再试
        }
        try {
            return new ZipFile(file.toFile(), Charset.forName("GBK"));
        } catch (Exception e) {
            return new ZipFile(file.toFile(), StandardCharsets.UTF_8);
        }
    }

    private static String decodeText(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.indexOf('\uFFFD') >= 0) {
            try {
                String gbk = new String(bytes, Charset.forName("GBK"));
                if (gbk.indexOf('\uFFFD') < 0) {
                    return gbk;
                }
            } catch (Exception ignored) {
                // 解不出来就按 UTF-8 返回
            }
        }
        return text;
    }

    private boolean writable(Path target) {
        Path norm = target.toAbsolutePath().normalize();
        return inside(norm, workspace.root())
                || inside(norm, Path.of("D:/data"))
                || inside(norm, Path.of("D:/work"));
    }

    private static boolean inside(Path target, Path root) {
        return target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize());
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1fMB", bytes / (1024.0 * 1024.0));
    }
}
