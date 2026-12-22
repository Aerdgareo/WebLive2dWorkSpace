package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 工作区接口：
 * - GET /ai/workspace           当前工作区
 * - PUT /ai/workspace           保存工作区（path 留空恢复默认目录）
 * - GET /ai/workspace/browse?path=  浏览目录，页面逐级点选用
 */
@RestController
@RequestMapping("/ai/workspace")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class WorkspaceController {

    private final WorkspaceService service;

    public WorkspaceController(WorkspaceService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> get() {
        return service.snapshot();
    }

    @PutMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body) {
        try {
            return service.update(body);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @GetMapping("/browse")
    public Map<String, Object> browse(@RequestParam(name = "path", required = false) String path) {
        return service.browse(path);
    }
}
