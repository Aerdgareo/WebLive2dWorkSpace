package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.ExperienceService;
import com.example.ai_pet_demo.Service.MemoryService;
import com.example.ai_pet_demo.Service.SummaryService;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 记忆、画像、经验接口：
 * - GET    /ai/memory?conversationId=  画像 + 记忆列表 + 该会话的摘要 + 做事经验
 * - DELETE /ai/memory/{id}      删掉一条记忆
 * - POST   /ai/memory/clear     清空画像和记忆
 * - POST   /ai/memory/profile   新增 / 修改画像项（值为空表示删除该项）
 * - POST   /ai/memory/experience        手动加一条做事经验
 * - DELETE /ai/memory/experience/{id}   删掉一条做事经验
 */
@RestController
@RequestMapping("/ai/memory")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class MemoryController {

    private final MemoryService service;
    private final SummaryService summaryService;
    private final ExperienceService experienceService;

    public MemoryController(MemoryService service, SummaryService summaryService,
                            ExperienceService experienceService) {
        this.service = service;
        this.summaryService = summaryService;
        this.experienceService = experienceService;
    }

    @GetMapping
    public Map<String, Object> list(@RequestParam(name = "conversationId", required = false) String conversationId,
                                    @RequestParam(name = "mode", required = false) String mode) {
        Map<String, Object> result = new LinkedHashMap<>(service.list(mode));
        result.put("mode", "pet".equals(mode) ? "pet" : "work");
        result.put("summary", summaryService.summaryFor(conversationId));
        result.put("experiences", experienceService.list());
        return result;
    }

    @PostMapping("/experience")
    public Map<String, Object> addExperience(@RequestBody Map<String, Object> body) {
        String text = body == null || body.get("text") == null ? "" : String.valueOf(body.get("text"));
        String tag = body == null || body.get("tag") == null ? "" : String.valueOf(body.get("tag"));
        experienceService.add(text, tag);
        return Map.of("experiences", experienceService.list());
    }

    @DeleteMapping("/experience/{id}")
    public Map<String, Object> deleteExperience(@PathVariable String id) {
        experienceService.delete(id);
        return Map.of("experiences", experienceService.list());
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id,
                                      @RequestParam(name = "mode", required = false) String mode) {
        service.delete(mode, id);
        return Map.of("ok", true);
    }

    @PostMapping("/clear")
    public Map<String, Object> clear(@RequestParam(name = "mode", required = false) String mode) {
        service.clear(mode);
        return Map.of("ok", true);
    }

    @PostMapping("/profile")
    public Map<String, Object> profile(@RequestBody Map<String, Object> body,
                                       @RequestParam(name = "mode", required = false) String mode) {
        service.updateProfile(mode, body);
        return service.list(mode);
    }
}
