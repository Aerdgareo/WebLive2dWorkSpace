package com.example.ai_pet_demo.Controller;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.DisplayTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 给页面预览「清月打开的图片/文件」提供内容。
 * GET /ai/open?path=绝对路径 —— 只放行图片、常见文本/代码与 PDF。
 */
@RestController
@RequestMapping("/ai")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class OpenFileController {

    private final DisplayTools displayTools;

    public OpenFileController(DisplayTools displayTools) {
        this.displayTools = displayTools;
    }

    @GetMapping(value = "/open")
    public ResponseEntity<?> open(@RequestParam(name = "path") String path) {
        try {
            Path file = displayTools.resolve(path);
            String error = DisplayTools.validate(file);
            if (error != null) {
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", error));
            }
            byte[] bytes = Files.readAllBytes(file);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(DisplayTools.mime(file)))
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(bytes);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("message", "打开文件失败：" + e.getMessage()));
        }
    }
}
