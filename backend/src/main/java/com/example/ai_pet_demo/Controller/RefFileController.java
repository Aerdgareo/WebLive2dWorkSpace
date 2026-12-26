package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.RefFileService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Map;

/**
 * 引用文件接口（不限扩展名）：
 * - POST   /ai/refs          上传任意文件（multipart，字段名 file）
 * - POST   /ai/refs/path     按本机绝对路径引用（body: {"path": "C:/..."}）
 * - GET    /ai/refs/{id}     读取文件原始字节（图片预览、下载）
 * - DELETE /ai/refs/{id}     删除引用副本
 */
@RestController
@RequestMapping("/ai/refs")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class RefFileController {

    private final RefFileService service;

    public RefFileController(RefFileService service) {
        this.service = service;
    }

    @PostMapping
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        try {
            RefFileService.RefInfo info = service.save(file);
            if (info == null) {
                throw new IllegalArgumentException("保存失败");
            }
            return Map.of("ref", RefFileService.toMap(info));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存失败：" + e.getMessage());
        }
    }

    @PostMapping("/path")
    public Map<String, Object> importPath(@RequestBody Map<String, Object> body) {
        String path = body == null || body.get("path") == null ? "" : String.valueOf(body.get("path"));
        try {
            RefFileService.RefInfo info = service.importPath(path);
            if (info == null) {
                throw new IllegalArgumentException("保存失败");
            }
            return Map.of("ref", RefFileService.toMap(info));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "保存失败：" + e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Resource> read(@PathVariable String id) {
        Path file;
        try {
            file = service.resolveExisting(id);
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文件不存在");
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
        String encoded = URLEncoder.encode(file.getFileName().toString(), StandardCharsets.UTF_8).replace("+", "%20");
        MediaType mediaType;
        try {
            mediaType = MediaType.parseMediaType(service.contentType(file));
        } catch (Exception e) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }
        Resource resource = new FileSystemResource(file);
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + encoded)
                .body(resource);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        try {
            Path file = service.resolveExisting(id);
            Files.deleteIfExists(file);
            return Map.of("ok", true);
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文件不存在");
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }
}
