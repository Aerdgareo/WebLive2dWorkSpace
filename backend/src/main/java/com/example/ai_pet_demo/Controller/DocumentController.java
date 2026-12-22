package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.DocumentService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 文档库接口：
 * - GET    /ai/documents          文档列表
 * - POST   /ai/documents          上传文档（multipart，字段名 file）
 * - GET    /ai/documents/{id}     读取正文
 * - PUT    /ai/documents/{id}     保存正文（body: {"content": "..."}）
 * - POST   /ai/documents/{id}/rename  重命名（body: {"name": "..."}）
 * - DELETE /ai/documents/{id}     删除
 */
@RestController
@RequestMapping("/ai/documents")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class DocumentController {

    private final DocumentService service;

    public DocumentController(DocumentService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list() {
        return Map.of("documents", service.list());
    }

    @PostMapping
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        try {
            return Map.of("document", service.save(file));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存失败：" + e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public Map<String, Object> read(@PathVariable String id) {
        String content = call(() -> service.read(id), "读取");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("name", id);
        result.put("content", content);
        result.put("editable", true);
        return result;
    }

    @PutMapping("/{id}")
    public Map<String, Object> write(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String content = body == null || body.get("content") == null ? "" : String.valueOf(body.get("content"));
        return Map.of("document", call(() -> service.write(id, content), "保存"));
    }

    @PostMapping("/{id}/rename")
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String name = body == null || body.get("name") == null ? "" : String.valueOf(body.get("name"));
        return Map.of("document", call(() -> service.rename(id, name), "重命名"));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        try {
            service.delete(id);
            return Map.of("ok", true);
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文档不存在");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    /** 把受检异常统一翻成 HTTP 状态，省得每个方法各写一遍 try-catch */
    private <T> T call(Action<T> action, String what) {
        try {
            return action.run();
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文档不存在");
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, what + "失败：" + e.getMessage());
        }
    }

    @FunctionalInterface
    private interface Action<T> {
        T run() throws IOException;
    }
}
