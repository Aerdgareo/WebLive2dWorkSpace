package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.ScheduledJobService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 定时任务接口：
 * - GET    /ai/jobs              任务列表
 * - POST   /ai/jobs              新建任务
 * - POST   /ai/jobs/{id}/toggle  启用 / 暂停
 * - POST   /ai/jobs/{id}/run     立刻执行一次
 * - DELETE /ai/jobs/{id}         删除
 * - GET    /ai/jobs/events?since= 增量取执行结果（页面轮询）
 */
@RestController
@RequestMapping("/ai/jobs")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class JobController {

    private final ScheduledJobService service;

    public JobController(ScheduledJobService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list() {
        return Map.of("jobs", service.list());
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        try {
            return Map.of("job", service.create(body));
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @PostMapping("/{id}/toggle")
    public Map<String, Object> toggle(@PathVariable String id) {
        try {
            return Map.of("job", service.toggle(id));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    @PostMapping("/{id}/run")
    public Map<String, Object> run(@PathVariable String id) {
        try {
            service.runNow(id);
            return Map.of("ok", true);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        service.delete(id);
        return Map.of("ok", true);
    }

    @GetMapping("/events")
    public Map<String, Object> events(@RequestParam(name = "since", defaultValue = "0") long since) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("now", service.now());
        result.put("events", service.eventsSince(since));
        return result;
    }
}
