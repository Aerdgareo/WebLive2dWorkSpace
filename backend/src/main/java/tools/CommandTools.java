package tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 受控本地命令执行工具：让清月能直接跑技能包里的 CLI（comfyui-skill、node、danbooru-tags.exe 等）。
 *
 * 安全边界：
 * - 只拦破坏性/系统级指令，不开放任意磁盘格式化、关机、强杀进程、删注册表等操作；
 * - 超时强制结束、输出长度封顶，结果重定向到临时文件避免管道写满卡死；
 * - 子进程 PATH 自动合并注册表里最新的用户 PATH，后端不必重启也能找到新装的 CLI。
 */
@Component
public class CommandTools {

    private static final Logger log = LoggerFactory.getLogger(CommandTools.class);

    private static final int MAX_COMMAND_CHARS = 4000;
    private static final int MAX_OUTPUT_CHARS = 12000;
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;
    private static final int MAX_TIMEOUT_SECONDS = 300;

    /** 明确禁止的高危片段，按小写匹配整条命令 */
    private static final String[] BLOCKED = {
            "format ", "diskpart", "shutdown", "taskkill", "reg delete",
            "rmdir /s", "rd /s", "del /f", "del /s", "rm -rf",
            "remove-item", "mkfs", "bcdedit", "vssadmin", "cipher /w",
            "invoke-expression", "| iex", "; iex"
    };

    @Tool(description = "在本地终端执行命令并返回退出码与输出。可用来运行 comfyui-skill（注意命令名没有 -cli 后缀）、node 脚本、技能包里的 exe 等；PATH 会自动补齐最新用户环境变量。禁止用于格式化、关机、强杀进程、删注册表等破坏性操作")
    public String runCommand(
            @ToolParam(description = "要执行的命令，例如 comfyui-skill --version 或 comfyui-skill --json --dir \"...\" server status") String command,
            @ToolParam(description = "可选的工作目录；留空则使用后端当前目录", required = false) String cwd,
            @ToolParam(description = "超时秒数，默认 60，最大 300", required = false) int timeoutSeconds
    ) {
        if (command == null || command.isBlank()) {
            return "命令不能为空";
        }
        command = command.trim();
        if (command.length() > MAX_COMMAND_CHARS) {
            return "命令过长（上限 " + MAX_COMMAND_CHARS + " 字符）";
        }
        String lower = command.toLowerCase(Locale.ROOT);
        for (String bad : BLOCKED) {
            if (lower.contains(bad)) {
                return "出于安全限制，拒绝执行包含「" + bad.trim() + "」的破坏性命令：" + command;
            }
        }
        int timeout = timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS
                : Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS);

        Path workDir = Path.of(System.getProperty("user.dir"));
        if (cwd != null && !cwd.isBlank()) {
            try {
                Path requested = Path.of(cwd.trim()).toAbsolutePath().normalize();
                if (!Files.isDirectory(requested)) {
                    return "工作目录不存在：" + requested;
                }
                workDir = requested;
            } catch (Exception e) {
                return "工作目录无效：" + cwd + "（" + e.getMessage() + "）";
            }
        }

        Path outputFile = null;
        try {
            outputFile = Files.createTempFile("qingyue-cmd-", ".log");
            // chcp 65001 让 cmd 及子进程按 UTF-8 输出，避免中文乱码
            ProcessBuilder pb = new ProcessBuilder(
                    "cmd.exe", "/c", "chcp 65001 >nul & " + command);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            pb.redirectOutput(outputFile.toFile());
            pb.environment().put("PATH", mergedPath(pb.environment().get("PATH")));

            log.info("执行本地命令：{}（cwd={}, timeout={}s）", command, workDir, timeout);
            Process process = pb.start();
            boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            byte[] bytes = Files.readAllBytes(outputFile);
            String output = decode(bytes);
            if (output.length() > MAX_OUTPUT_CHARS) {
                output = output.substring(0, MAX_OUTPUT_CHARS)
                        + "\n……（输出过长，已截断，共 " + output.length() + " 字符）";
            }
            if (output.isBlank()) {
                output = "（无输出）";
            }
            return "退出码：" + (finished ? process.exitValue() : "超时已终止")
                    + "\n工作目录：" + workDir
                    + "\n命令：" + command
                    + "\n--- 输出 ---\n" + output;
        } catch (Exception e) {
            return "命令执行失败：" + e.getMessage();
        } finally {
            if (outputFile != null) {
                try {
                    Files.deleteIfExists(outputFile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 把最新的用户 PATH 与常见 CLI 安装目录并入子进程 PATH，解决后端进程启动后 PATH 变更不可见的问题 */
    private static String mergedPath(String processPath) {
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        if (processPath != null) {
            for (String part : processPath.split(";")) {
                if (!part.isBlank()) {
                    parts.add(part.trim());
                }
            }
        }
        String userPath = readUserPath();
        if (userPath != null) {
            for (String part : userPath.split(";")) {
                if (!part.isBlank()) {
                    parts.add(part.trim().replace("%USERPROFILE%", System.getProperty("user.home")));
                }
            }
        }
        // 注册表读取可能受运行环境限制，再直接扫描常见安装目录兜底
        String home = System.getProperty("user.home");
        if (home != null) {
            addPythonScriptDirs(parts, Path.of(home, "AppData", "Roaming", "Python"));
            addPythonScriptDirs(parts, Path.of(home, "AppData", "Local", "Programs", "Python"));
            addIfDirectory(parts, Path.of(home, "AppData", "Roaming", "npm"));
            addIfDirectory(parts, Path.of(home, ".dotnet", "tools"));
        }
        return String.join(";", parts);
    }

    private static void addPythonScriptDirs(LinkedHashSet<String> parts, Path root) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (var stream = Files.list(root)) {
            stream.filter(p -> Files.isDirectory(p) && p.getFileName().toString().startsWith("Python3"))
                    .map(p -> p.resolve("Scripts"))
                    .forEach(p -> addIfDirectory(parts, p));
        } catch (Exception ignored) {
        }
    }

    private static void addIfDirectory(LinkedHashSet<String> parts, Path dir) {
        if (Files.isDirectory(dir)) {
            parts.add(dir.toAbsolutePath().normalize().toString());
        }
    }

    private static String readUserPath() {
        try {
            ProcessBuilder pb = new ProcessBuilder("reg.exe", "query", "HKCU\\Environment", "/v", "Path");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String text = new String(p.getInputStream().readAllBytes(), Charset.defaultCharset());
            p.waitFor(3, TimeUnit.SECONDS);
            for (String line : text.split("\\R")) {
                int idx = line.indexOf("REG_");
                if (idx > 0 && line.substring(0, idx).toLowerCase(Locale.ROOT).contains("path")) {
                    return line.substring(idx).replaceFirst("REG_[A-Z_]+", "").trim();
                }
            }
        } catch (Exception ignored) {
            // 读不到就沿用继承的 PATH
        }
        return null;
    }

    private static String decode(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        if (!utf8.contains("\uFFFD")) {
            return utf8;
        }
        try {
            return new String(bytes, Charset.forName("GBK"));
        } catch (Exception ignored) {
            return utf8;
        }
    }
}
