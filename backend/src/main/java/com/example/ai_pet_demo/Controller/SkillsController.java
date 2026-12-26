package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.SkillsService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 技能库接口（Agent Skills 标准）：
 * - GET    /ai/skills                  全部技能（含 name / title / 用途 / 正文 / 随包文件清单 / 是否启用）
 * - POST   /ai/skills                  新建技能
 * - PUT    /ai/skills/{id}             修改技能（名称 / 标识 / 用途 / 正文 / 许可 / 工具 / 开关）
 * - DELETE /ai/skills/{id}             删除技能
 * - POST   /ai/skills/import           导入技能包（标准 zip / SKILL.md / 旧版 JSON）
 * - GET    /ai/skills/export           导出标准技能包 zip（<name>/SKILL.md + 随包文件）
 * - GET    /ai/skills/{id}/resource    预览某个随包文件
 * - POST   /ai/skills/{id}/open        在系统文件管理器里打开某条技能的目录
 * - POST   /ai/skills/open-root        在系统文件管理器里打开技能库根目录
 * - POST   /ai/skills/reset            把内置技能补回来
 */
@RestController
@RequestMapping("/ai/skills")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class SkillsController {

    private final SkillsService service;

    public SkillsController(SkillsService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skills", service.list());
        return result;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("skill", service.create(body));
            result.put("skills", service.list());
            return result;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        try {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("skill", service.update(id, body));
            result.put("skills", service.list());
            return result;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        try {
            service.delete(id);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("skills", service.list());
            return result;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    @PostMapping("/import")
    public Map<String, Object> importSkills(@RequestBody Map<String, Object> body) {
        try {
            return service.importPack(body);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /** 导出标准技能包 zip，可直接拖进别的支持 Agent Skills 的工具 */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export() {
        byte[] zip = service.exportZip();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"qingyue-skills.zip\"");
        headers.setContentLength(zip.length);
        return new ResponseEntity<>(zip, headers, HttpStatus.OK);
    }

    /** 预览随包文件（文本前 2 万字；二进制只返回类型和大小） */
    @GetMapping("/{id}/resource")
    public Map<String, Object> resource(@PathVariable String id, @RequestParam("path") String path) {
        try {
            return service.resourcePreview(id, path);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }

    /** 在系统文件管理器里打开这条技能的目录（SKILL.md 和随包文件都在里面） */
    @PostMapping("/{id}/open")
    public Map<String, Object> openFolder(@PathVariable String id) {
        try {
            return service.openFolder(id);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    /** 在系统文件管理器里打开技能库根目录（~/.qingyue/skills） */
    @PostMapping("/open-root")
    public Map<String, Object> openRootFolder() {
        try {
            return service.openRootFolder();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("skills", service.restoreBuiltins());
        return result;
    }
}
