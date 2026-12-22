package tools;

import com.example.ai_pet_demo.Service.WorkspaceService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 文件操作工具类
 *
 * 这个类里的每个方法，AI 都可以调用。
 * @Tool 注解告诉 AI 这个方法能干什么，
 * @ToolParam 注解告诉 AI 每个参数是什么意思。
 *
 * 路径规则：绝对路径照常用；相对路径按页面选的工作区解析，
 * 这样用户说「看看 docs 目录」时也能落到工作区里的 docs。
 */
@Component   // 让 Spring 自动管理这个类（自动创建对象并注册到容器中）
public class FileTools {

    private final WorkspaceService workspace;

    public FileTools(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    // ================================================================
    //  @Tool 注解详解
    // ================================================================
    //  @Tool 是 Spring AI 提供的注解，贴在方法上，作用是：
    //  1. 告诉 AI："这个方法是一个可调用的工具"
    //  2. description 参数：用自然语言描述这个工具能干什么
    //     → AI 靠这段文字来理解工具的用途，写得越清楚，AI 调用得越准确
    //  3. Spring AI 会自动扫描所有带 @Tool 注解的方法，生成工具描述发给大模型
    //
    //  @ToolParam 注解详解：
    //  1. 贴在方法的参数上，告诉 AI 这个参数是什么意思
    //  2. description 参数：用自然语言描述参数的含义和格式
    //     → AI 会根据用户的问题自动填入参数值
    //     → 例如用户说"看看 D:/data"，AI 会自动把 "D:/data" 填入参数
    // ================================================================

    /**
     * 工具1：列出目录下的文件
     *
     * @Tool(description = "...") 的 description 非常重要！
     * AI 靠这段文字来理解工具的用途。
     * 写得越清楚，AI 调用得越准确。
     *
     * @ToolParam(description = "...") 告诉 AI 每个参数的含义。
     * AI 会根据用户的问题自动填入参数值。
     * 例如用户说"看看 D:/data"，AI 会自动填入 "D:/data"。
     */
    @Tool(description = "列出指定目录下的所有文件和文件夹名称")
    public String listFiles(
            @ToolParam(description = "要查看的目录路径，例如 D:/data；相对路径按工作区算") String directoryPath
    ) {
        // 第一步：相对路径按工作区解析，绝对路径照常（只是记录路径，不会创建真实文件）
        File dir = workspace.resolve(directoryPath).toFile();

        // 第二步：安全检查
        if (!dir.exists()) {
            return "错误：路径不存在 — " + directoryPath;
        }
        if (!dir.isDirectory()) {
            return "错误：这不是一个文件夹 — " + directoryPath;
        }

        // 第三步：获取目录下所有文件名
        String[] files = dir.list();
        if (files == null || files.length == 0) {
            return "该目录下没有任何文件。";
        }

        // 第四步：拼接结果返回给 AI
        // StringBuilder 用于高效拼接大量字符串（比用 + 号拼接更快）
        StringBuilder sb = new StringBuilder();
        sb.append("目录 ").append(directoryPath).append(" 下共有 ")
                .append(files.length).append(" 个文件/文件夹：\n");
        for (String name : files) {
            sb.append("  - ").append(name).append("\n");
        }
        return sb.toString();
    }

    /**
     * 工具2：读取文件内容
     *
     * @Tool 的 description 告诉 AI：这个工具能读取文件内容。
     * @ToolParam 告诉 AI：需要传入文件的完整路径。
     *
     * 注意：返回值是 String 类型，执行结果会原样返回给 AI，
     * AI 再用自然语言组织后回复用户。
     */
    @Tool(description = "读取指定文件的文本内容")
    public String readFile(
            @ToolParam(description = "文件的完整路径，例如 D:/data/test.txt；相对路径按工作区算") String filePath
    ) {
        File file = workspace.resolve(filePath).toFile();

        // 安全检查
        if (!file.exists()) {
            return "错误：文件不存在 — " + filePath;
        }
        if (file.isDirectory()) {
            return "错误：这是一个文件夹，不是文件 — " + filePath;
        }
        // 限制文件大小（1MB = 1024 * 1024 字节），防止读取超大文件导致内存溢出
        if (file.length() > 1024 * 1024) {
            return "错误：文件太大（超过1MB），为了安全不读取。";
        }

        try {
            // Files.readAllBytes() 一次性读取文件全部内容，返回字节数组
            // new String(bytes) 把字节数组转成字符串
            String content = new String(java.nio.file.Files.readAllBytes(file.toPath()));
            return "文件内容如下：\n" + content;
        } catch (Exception e) {
            return "读取失败：" + e.getMessage();
        }
    }

    /**
     * 工具3：写入文件
     *
     * 这个工具有两个参数：
     * - filePath：文件路径（AI 从用户问题中提取）
     * - content：要写入的内容（AI 从用户问题中提取）
     *
     * 安全措施：只允许写入工作区和 D:/data、D:/work，
     * 防止 AI 被诱导写入系统目录。
     */
    @Tool(description = "将文本内容写入指定文件，如果文件不存在会自动创建")
    public String writeFile(
            @ToolParam(description = "文件的完整路径，例如 D:/data/note.txt；相对路径按工作区算") String filePath,
            @ToolParam(description = "要写入的文本内容") String content
    ) {
        Path target = workspace.resolve(filePath);

        // 安全检查：只允许写入工作区（含子目录）和 D:/data、D:/work，
        // 防止 AI 被诱导覆盖系统目录里的文件
        boolean allowed = inside(target, workspace.root())
                || inside(target, Path.of("D:/data"))
                || inside(target, Path.of("D:/work"));
        if (!allowed) {
            return "错误：只允许写入工作区（" + workspace.currentPath() + "）、D:/data 和 D:/work 目录。";
        }

        File file = target.toFile();
        try {
            // file.getParentFile() 获取父目录对象
            // mkdirs() 创建目录，包括所有不存在的父目录
            // 例如写入 D:/data/a/b/note.txt，如果 D:/data/a/b 不存在，会自动创建
            file.getParentFile().mkdirs();

            // Files.write() 写入文件内容
            // content.getBytes() 把字符串转成字节数组
            java.nio.file.Files.write(file.toPath(), content.getBytes());
            return "文件写入成功：" + filePath;
        } catch (Exception e) {
            return "写入失败：" + e.getMessage();
        }
    }

    /**
     * 工具4：递归搜索文件
     *
     * 和 listFiles 只能看一层目录不同，这里会在所有子目录里一层层往下找，
     * 找出文件名中包含关键字的文件和文件夹。
     *
     * 用到的几个关键点：
     * - Files.walk(起始路径, 最大深度)：返回一个"文件流"，会把所有层级的路径都遍历出来
     * - 遍历时用 getFileName() 取出文件名，转成小写后做 contains 判断，实现不区分大小写
     * - 设置了最大深度和最大结果数，避免目录特别大时搜索太慢、返回内容太长
     */
    @Tool(description = "在指定目录下递归搜索所有子目录，返回文件名（或文件夹名）包含指定关键字的完整路径")
    public String searchFiles(
            @ToolParam(description = "搜索的起始目录路径，例如 D:/data；相对路径按工作区算") String directoryPath,
            @ToolParam(description = "要查找的文件名关键字，不区分大小写，例如 report") String keyword
    ) {
        File dir = workspace.resolve(directoryPath).toFile();

        if (!dir.exists()) {
            return "错误：路径不存在 — " + directoryPath;
        }
        if (!dir.isDirectory()) {
            return "错误：这不是一个文件夹 — " + directoryPath;
        }

        String key = keyword == null ? "" : keyword.trim().toLowerCase();
        if (key.isEmpty()) {
            return "错误：搜索关键字不能为空。";
        }

        // 限制遍历深度和返回条数，防止在超大目录下搜索过久
        final int MAX_DEPTH = 20;
        final int MAX_RESULTS = 100;

        Path root = dir.toPath();
        List<String> matches = new ArrayList<>();
        boolean truncated = false;

        // try-with-resources：遍历结束后自动关闭文件流
        try (Stream<Path> stream = Files.walk(root, MAX_DEPTH)) {
            Iterator<Path> iterator = stream.iterator();
            while (iterator.hasNext()) {
                Path current = iterator.next();

                // 起始目录本身不参与匹配
                if (current.equals(root)) {
                    continue;
                }

                Path fileName = current.getFileName();
                String name = fileName == null ? "" : fileName.toString().toLowerCase();
                if (!name.contains(key)) {
                    continue;
                }

                if (matches.size() >= MAX_RESULTS) {
                    truncated = true;
                    break;
                }
                matches.add(current.toString());
            }
        } catch (IOException | UncheckedIOException e) {
            // 遇到没有权限访问的子目录时，把已经找到的结果返回给 AI
            if (matches.isEmpty()) {
                return "搜索失败：" + e.getMessage();
            }
        }

        if (matches.isEmpty()) {
            return "在 " + directoryPath + " 下没有找到文件名包含 \"" + keyword + "\" 的条目。";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("在 ").append(directoryPath).append(" 下共找到 ")
                .append(matches.size()).append(" 个文件名包含 \"")
                .append(keyword).append("\" 的条目：\n");
        for (String match : matches) {
            sb.append("  - ").append(match).append("\n");
        }
        if (truncated) {
            sb.append("（匹配结果过多，只显示前 ").append(MAX_RESULTS).append(" 条）");
        }
        return sb.toString();
    }

    /**
     * 工具5：删除文件
     *
     * 删除是不可撤销的操作，所以这里多做一层保护：
     * - 路径不存在、是文件夹时直接拒绝，只允许删除单个文件
     * - 删除失败（文件被占用、没有权限等）时把原因返回给 AI
     */
    @Tool(description = "删除指定的文件（只能删除文件，不能删除文件夹）")
    public String deleteFile(
            @ToolParam(description = "要删除的文件的完整路径，例如 D:/data/old.txt；相对路径按工作区算") String filePath
    ) {
        File file = workspace.resolve(filePath).toFile();

        if (!file.exists()) {
            return "错误：文件不存在 — " + filePath;
        }
        if (file.isDirectory()) {
            return "错误：这是一个文件夹，本工具只能删除文件 — " + filePath;
        }

        try {
            // Files.delete() 删除文件，文件不存在时会抛出异常（上面已提前判断）
            Files.delete(file.toPath());
            return "文件已删除：" + filePath;
        } catch (Exception e) {
            return "删除失败：" + e.getMessage();
        }
    }

    /** target 是否落在 root 目录（含子目录）里 */
    private static boolean inside(Path target, Path root) {
        return target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize());
    }
}
