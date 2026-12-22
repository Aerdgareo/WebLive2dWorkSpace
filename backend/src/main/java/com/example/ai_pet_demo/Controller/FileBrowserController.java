package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作区文件面板：主窗口左侧「文件」页签用，只允许操作工作区里的内容。
 *
 * - GET    /ai/workspace/tree?path=   列一个目录（子文件夹 + 文件）
 * - GET    /ai/workspace/file?path=   读一个文本文件
 * - PUT    /ai/workspace/file         保存文件内容（body: path + content）
 * - POST   /ai/workspace/file         新建空文件（body: path）
 * - POST   /ai/workspace/folder       新建文件夹（body: path）
 * - DELETE /ai/workspace/file?path=   删除文件（只能删文件）
 */
@RestController
@RequestMapping("/ai/workspace")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class FileBrowserController {

    /** 预览上限：再大的文件不适合塞进弹窗 */
    private static final int MAX_READ = 1024 * 1024;
    /** 单个目录最多列出多少条，防止超大目录卡住页面 */
    private static final int MAX_ITEMS = 500;

    private final WorkspaceService workspace;

    public FileBrowserController(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    @GetMapping("/tree")
    public Map<String, Object> tree(@RequestParam(name = "path", required = false) String path) throws IOException {
        Path dir = insideDir(path);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("这不是一个文件夹：" + dir);
        }

        List<Map<String, Object>> dirs = new ArrayList<>();
        List<Map<String, Object>> files = new ArrayList<>();
        File[] children = dir.toFile().listFiles();
        if (children != null) {
            Arrays.sort(children, Comparator.comparing((File file) -> !file.isDirectory())
                    .thenComparing(file -> file.getName().toLowerCase()));
            for (File child : children) {
                if (dirs.size() + files.size() >= MAX_ITEMS) {
                    break;
                }
                if (child.isDirectory()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", child.getName());
                    item.put("path", child.getPath());
                    dirs.add(item);
                } else {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", child.getName());
                    item.put("path", child.getPath());
                    item.put("size", child.length());
                    item.put("modified", child.lastModified());
                    files.add(item);
                }
            }
        }

        Path root = workspace.root().toAbsolutePath().normalize();
        Path parent = dir.getParent();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", dir.toString());
        result.put("root", root.toString());
        result.put("parent", parent == null || !parent.startsWith(root) ? "" : parent.toString());
        result.put("dirs", dirs);
        result.put("files", files);
        return result;
    }

    @GetMapping("/file")
    public Map<String, Object> read(@RequestParam(name = "path") String path) throws IOException {
        Path file = inside(path);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("文件不存在：" + file);
        }
        if (Files.size(file) > MAX_READ) {
            throw new IllegalArgumentException("文件超过 1MB，不在页面里预览");
        }
        String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        if (text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("这是二进制文件，不能当文本打开");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", file.toString());
        result.put("name", file.getFileName().toString());
        result.put("size", Files.size(file));
        result.put("modified", Files.getLastModifiedTime(file).toMillis());
        result.put("content", text);
        return result;
    }

    @PutMapping("/file")
    public Map<String, Object> save(@RequestBody Map<String, Object> body) throws IOException {
        Path file = inside(text(body.get("path")));
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException("这是文件夹，不能当文件保存");
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, text(body.get("content")), StandardCharsets.UTF_8);
        return Map.of("ok", true, "path", file.toString(), "size", Files.size(file));
    }

    @PostMapping("/file")
    public Map<String, Object> createFile(@RequestBody Map<String, Object> body) throws IOException {
        Path file = forCreate(body.get("path"));
        createParent(file);
        Files.writeString(file, "", StandardCharsets.UTF_8);
        return Map.of("ok", true, "path", file.toString());
    }

    @PostMapping("/folder")
    public Map<String, Object> createFolder(@RequestBody Map<String, Object> body) throws IOException {
        Path dir = forCreate(body.get("path"));
        Files.createDirectories(dir);
        return Map.of("ok", true, "path", dir.toString());
    }

    @DeleteMapping("/file")
    public Map<String, Object> delete(@RequestParam(name = "path") String path) throws IOException {
        Path file = inside(path);
        if (!Files.exists(file)) {
            throw new IllegalArgumentException("文件不存在：" + file);
        }
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException("这里只能删文件，文件夹请在资源管理器里删");
        }
        Files.delete(file);
        return Map.of("ok", true, "path", file.toString());
    }

    // ==================== 校验 ====================

    /** 解析路径，并保证落在工作区里 */
    private Path inside(String raw) {
        Path root = workspace.root().toAbsolutePath().normalize();
        Path path = workspace.resolve(raw).toAbsolutePath().normalize();
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("只能操作工作区里的文件，换个工作区再试");
        }
        if (path.equals(root)) {
            throw new IllegalArgumentException("不能把工作区根目录当成文件");
        }
        return path;
    }

    /** 和 inside 一样，但允许直接列工作区根目录 */
    private Path insideDir(String raw) {
        Path root = workspace.root().toAbsolutePath().normalize();
        if (raw == null || raw.isBlank()) {
            return root;
        }
        Path path = workspace.resolve(raw).toAbsolutePath().normalize();
        if (!path.startsWith(root)) {
            throw new IllegalArgumentException("只能看工作区里的目录，换个工作区再试");
        }
        return path;
    }

    /** 新建时的路径：同样要在工作区里，名字合法、且不存在同名 */
    private Path forCreate(Object raw) {
        String value = text(raw);
        Path path = inside(value);
        String name = path.getFileName() == null ? "" : path.getFileName().toString();
        if (name.isBlank()) {
            throw new IllegalArgumentException("名字不能为空");
        }
        if (name.matches(".*[\\\\/:*?\"<>|].*") || ".".equals(name) || "..".equals(name)) {
            throw new IllegalArgumentException("名字里不能有 \\ / : * ? \" < > |");
        }
        if (Files.exists(path)) {
            throw new IllegalArgumentException("已经有同名的了：" + name);
        }
        return path;
    }

    private static void createParent(Path path) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    // ==================== 出错时把原因带回页面 ====================

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> onBadRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<Map<String, Object>> onIoError(IOException e) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("message", "文件操作失败：" + e.getMessage()));
    }
}
