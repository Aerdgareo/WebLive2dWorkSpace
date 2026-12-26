package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.BackgroundTaskService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 后台任务接口：
 * - GET    /ai/tasks              运行中 + 最近完成的后台任务（页面轮询）
 * - POST   /ai/tasks/{id}/cancel  取消一条运行中的任务
 * - DELETE /ai/tasks/{id}         移除一条已完成记录
 */
@RestController
@RequestMapping("/ai/tasks")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class TaskController {

    private final BackgroundTaskService service;

    public TaskController(BackgroundTaskService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list() {
        return service.snapshot();
    }

    @PostMapping("/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        if (!service.cancel(id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在或已经结束");
        }
        return Map.of("ok", true);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> dismiss(@PathVariable String id) {
        service.dismiss(id);
        return Map.of("ok", true);
    }
}
