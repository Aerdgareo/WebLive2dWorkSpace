package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作区：AI 处理文件时的默认目录。
 *
 * 只做两件事：
 * 1. 记住用户在页面上选的目录（存在 ~/.qingyue/workspace.json，重启后还在）
 * 2. 把 AI 传进来的相对路径按这个目录解析，绝对路径照常使用
 *
 * 注意：工作区不限制访问范围，AI 想读别的路径时传绝对路径即可。
 */
@Service
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);
    /** 浏览目录时最多返回多少个子目录，防止在超大目录下列表卡住 */
    private static final int MAX_DIRS = 300;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Path storeFile;
    /** 没选过工作区时的默认值：用户主目录 */
    private final String defaultPath;

    /** 页面上保存的目录；空串表示还没选过 */
    private volatile String saved = "";

    public WorkspaceService(@Value("${ai.workspace.file:}") String storeFileConfig) {
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "workspace.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        this.defaultPath = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize().toString();
        load();
    }

    // ==================== 对外接口 ====================

    /** 当前工作区路径（目录已经不存在时退回默认目录） */
    public String currentPath() {
        String value = saved;
        if (value.isBlank()) {
            return defaultPath;
        }
        Path path = Path.of(value);
        return Files.isDirectory(path) ? path.toString() : defaultPath;
    }

    public Path root() {
        return Path.of(currentPath());
    }

    /** 拼在系统提示词后面的一句话：告诉模型相对路径按哪儿算 */
    public String contextFor() {
        return "\n当前工作区：" + currentPath()
                + "。用户说的相对路径（例如 docs/a.txt）都按这个目录解析；要访问别的目录可以用绝对路径。";
    }

    /** 相对路径按工作区解析，绝对路径原样返回 */
    public Path resolve(String raw) {
        if (raw == null || raw.isBlank()) {
            return root();
        }
        String text = raw.trim();
        // AI 有时会写成 "D:/data" 这种带正斜杠的绝对路径，Path 能识别
        Path path = Path.of(text);
        if (path.isAbsolute()) {
            return path.normalize();
        }
        return root().resolve(path).normalize();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", currentPath());
        result.put("defaultPath", defaultPath);
        result.put("file", storeFile.toString());
        return result;
    }

    /** 保存工作区；path 留空表示恢复默认目录 */
    public synchronized Map<String, Object> update(Map<String, Object> body) {
        String raw = body == null || body.get("path") == null ? "" : String.valueOf(body.get("path")).trim();
        if (raw.isEmpty()) {
            saved = "";
            save();
            return snapshot();
        }
        Path path = Path.of(raw);
        if (!path.isAbsolute()) {
            throw new IllegalArgumentException("工作区要填完整路径，例如 D:/data");
        }
        if (!Files.isDirectory(path)) {
            throw new IllegalArgumentException("这个目录不存在：" + raw);
        }
        saved = path.toAbsolutePath().normalize().toString();
        save();
        return snapshot();
    }

    /**
     * 浏览目录：给页面逐级点选用。
     * 返回当前目录、上级目录、子目录和所有盘符。
     */
    public Map<String, Object> browse(String raw) {
        Path target = raw == null || raw.isBlank() ? root() : resolve(raw);
        if (!Files.isDirectory(target)) {
            target = root();
        }

        List<Map<String, String>> dirs = new ArrayList<>();
        File[] children = target.toFile().listFiles(File::isDirectory);
        if (children != null) {
            Arrays.sort(children, Comparator.comparing(file -> file.getName().toLowerCase()));
            for (File child : children) {
                if (dirs.size() >= MAX_DIRS) {
                    break;
                }
                dirs.add(item(child.getName(), child.getPath()));
            }
        }

        List<Map<String, String>> drives = new ArrayList<>();
        for (File drive : File.listRoots()) {
            drives.add(item(drive.getPath(), drive.getPath()));
        }

        Path parent = target.getParent();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", target.toString());
        result.put("parent", parent == null ? "" : parent.toString());
        result.put("dirs", dirs);
        result.put("drives", drives);
        result.put("workspace", currentPath());
        return result;
    }

    // ==================== 内部实现 ====================

    private static Map<String, String> item(String name, String path) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("name", name);
        map.put("path", path);
        return map;
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(storeFile));
            String value = root.path("path").asText("");
            if (!value.isBlank() && Files.isDirectory(Path.of(value))) {
                this.saved = value;
            }
        } catch (Exception e) {
            log.warn("工作区配置读取失败，改用默认目录：{}", e.getMessage());
        }
    }

    private void save() {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", saved);
            Files.writeString(storeFile, mapper.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("工作区保存失败：" + e.getMessage());
        }
    }
}
