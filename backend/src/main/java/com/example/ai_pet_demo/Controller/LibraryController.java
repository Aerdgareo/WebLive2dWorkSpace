package com.example.ai_pet_demo.Controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * 「我的库」接口：只管理项目内真正要显示的模型。
 *
 * - 拖入的模型文件夹直接落到 frontend/live2d/models/model/<模型名>/
 * - 落盘后把模型配置复制成 index.json，并写入 models/model_list.json
 * - 支持从我的库移除（连同磁盘文件一起删除）
 *
 * 模型浏览、购物车导出都在独立的 live2d-browser 项目里，这里不再扫描外部库。
 */
@RestController
@RequestMapping("/library")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"})
public class LibraryController {

    public record NameRequest(String name) {
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path projectModels;
    private final Path modelDir;

    public LibraryController(@Value("${pet.library.project:../frontend/live2d/models}") String project) {
        this.projectModels = resolveDir(project, "live2d/models");
        this.modelDir = projectModels.resolve("model");
    }

    /** 依次尝试配置路径、../frontend/...、frontend/...，兼容从 backend 或项目根启动 */
    private static Path resolveDir(String configured, String frontendSuffix) {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path path = cwd.resolve(configured).normalize();
        if (Files.isDirectory(path)) {
            return path;
        }
        for (String prefix : new String[]{"../frontend/", "frontend/"}) {
            Path alt = cwd.resolve(prefix + frontendSuffix).normalize();
            if (Files.isDirectory(alt)) {
                return alt;
            }
        }
        return path;
    }

    /** 我的库现状 */
    @GetMapping("/project")
    public Map<String, Object> project() throws IOException {
        JsonNode data = readProjectList();
        List<String> models = new ArrayList<>();
        for (JsonNode node : data.path("models")) {
            models.add(node.asText());
        }
        List<Map<String, Object>> items = new ArrayList<>(models.size());
        for (String name : models) {
            items.add(Map.of(
                    "name", name,
                    "dir", "live2d/models/model/" + name,
                    "exists", Files.isDirectory(modelDir.resolve(name))
            ));
        }
        return Map.of(
                "models", models,
                "items", items,
                "dir", projectModels.toString()
        );
    }

    /**
     * 接收拖入的单个模型文件：model 为模型名，path 为模型目录内的相对路径。
     * 与 live2d-browser 不同，这里直接写进项目模型库，导入即可显示。
     */
    @PostMapping("/upload-model")
    public Map<String, Object> uploadModel(@RequestParam("model") String model,
                                           @RequestParam("path") String relPath,
                                           @RequestParam("file") MultipartFile file) throws IOException {
        if (model == null || model.isBlank() || relPath == null || relPath.isBlank() || file.isEmpty()) {
            return Map.of("ok", false, "message", "上传参数不完整");
        }
        Path rootDir = modelDir.resolve(safeName(model)).normalize();
        if (!rootDir.startsWith(modelDir)) {
            return Map.of("ok", false, "message", "非法模型名");
        }
        String rel = relPath.replace('\\', '/');
        while (rel.startsWith("/")) {
            rel = rel.substring(1);
        }
        Path target = rootDir.resolve(rel).normalize();
        if (!target.startsWith(rootDir)) {
            return Map.of("ok", false, "message", "非法文件路径");
        }
        Files.createDirectories(target.getParent());
        try (var in = file.getInputStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return Map.of("ok", true, "model", rootDir.getFileName().toString(), "dir", rootDir.toString());
    }

    /** 文件传完后登记：生成 index.json 并写进 model_list.json */
    @PostMapping("/register")
    public Map<String, Object> register(@RequestBody NameRequest request) throws IOException {
        if (request == null || request.name() == null || request.name().isBlank()) {
            return Map.of("ok", false, "message", "缺少模型名");
        }
        String name = safeName(request.name());
        Path dir = modelDir.resolve(name).normalize();
        if (!dir.startsWith(modelDir) || !Files.isDirectory(dir)) {
            return Map.of("ok", false, "message", "模型目录不存在：" + name);
        }
        Path setting = findSettingFile(dir);
        if (setting == null) {
            return Map.of("ok", false, "message", "没有找到 .model3.json 配置，不是有效的 Live2D 模型：" + name);
        }
        Path index = dir.resolve("index.json");
        if (!Files.isRegularFile(index)) {
            Files.copy(setting, index, StandardCopyOption.REPLACE_EXISTING);
        }
        boolean[] added = {false};
        updateProjectList(
                models -> {
                    boolean exists = false;
                    for (JsonNode node : models) {
                        if (node.asText().equals(name)) {
                            exists = true;
                            break;
                        }
                    }
                    if (!exists) {
                        models.add(name);
                        added[0] = true;
                    }
                },
                // 只有真的加进新模型才补一条台词，重复登记时不要多写
                messages -> {
                    if (added[0]) {
                        messages.add(name);
                    }
                }
        );
        return Map.of("ok", true, "name", name, "message", "已加入我的库：" + name);
    }

    /** 从我的库移除（连同磁盘文件） */
    @PostMapping("/remove")
    public Map<String, Object> remove(@RequestBody NameRequest request) throws IOException {
        if (request == null || request.name() == null || request.name().isBlank()) {
            return Map.of("ok", false, "message", "缺少模型名");
        }
        String name = request.name();
        Path target = modelDir.resolve(name).normalize();
        if (!target.startsWith(modelDir)) {
            return Map.of("ok", false, "message", "非法路径");
        }
        if (Files.exists(target)) {
            deleteDirectory(target);
        }
        updateProjectList(models -> {
            for (int i = models.size() - 1; i >= 0; i--) {
                if (models.get(i).asText().equals(name)) {
                    models.remove(i);
                }
            }
        }, messages -> {
            for (int i = messages.size() - 1; i >= 0; i--) {
                if (messages.get(i).asText().equals(name)) {
                    messages.remove(i);
                }
            }
        });
        return Map.of("ok", true, "name", name, "message", "已从我的库移除：" + name);
    }

    // ==================== 内部方法 ====================

    private JsonNode readProjectList() throws IOException {
        Path file = projectModels.resolve("model_list.json");
        if (!Files.isRegularFile(file)) {
            return mapper.createObjectNode();
        }
        return mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
    }

    private synchronized void updateProjectList(Consumer<ArrayNode> modelChange,
                                                Consumer<ArrayNode> messageChange) throws IOException {
        Path file = projectModels.resolve("model_list.json");
        ObjectNode data = Files.isRegularFile(file)
                ? (ObjectNode) mapper.readTree(Files.readString(file, StandardCharsets.UTF_8))
                : mapper.createObjectNode();
        ArrayNode models = data.withArray("models");
        ArrayNode messages = data.withArray("messages");
        modelChange.accept(models);
        messageChange.accept(messages);
        // messages 必须和 models 一一对应：旧数据里可能多出几条，会让「换模型」的台词串到别的模型上
        while (messages.size() > models.size()) {
            messages.remove(messages.size() - 1);
        }
        for (int i = messages.size(); i < models.size(); i++) {
            messages.add(models.get(i).asText());
        }
        Files.createDirectories(projectModels);
        mapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), data);
    }

    private String safeName(String name) {
        String cleaned = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        while (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        return cleaned.isBlank() ? "model" : cleaned;
    }

    private Path findSettingFile(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> candidates = stream.filter(Files::isRegularFile).filter(this::isModelSetting).toList();
            for (Path path : candidates) {
                if (path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".model3.json")) {
                    return path;
                }
            }
            return candidates.isEmpty() ? null : candidates.get(0);
        }
    }

    private boolean isModelSetting(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".model3.json") || name.endsWith(".model.json");
    }

    private void deleteDirectory(Path dir) throws IOException {
        try (Stream<Path> stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }
}
