package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.ModelConfigService;
import com.example.ai_pet_demo.util.ModelErrors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * 模型接口配置：
 * - GET  /ai/config         读取当前配置（接口地址 / API Key / 模型名）和默认值
 * - PUT  /ai/config         保存页面填的配置，下一轮请求立即生效
 * - POST /ai/config/models  按页面上的地址和密钥拉一次模型列表（GET /models）
 *
 * 主模型和视觉模型分别一份；字段留空表示用默认值。
 */
@RestController
@RequestMapping("/ai/config")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class ModelConfigController {

    private final ModelConfigService service;

    public ModelConfigController(ModelConfigService service) {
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

    /** 拉模型列表：body 里带页面上正在编辑的 baseUrl / apiKey（留空则用当前配置） */
    @PostMapping("/models")
    public Map<String, Object> models(@RequestBody(required = false) Map<String, Object> body) {
        String baseUrl = body == null || body.get("baseUrl") == null ? "" : String.valueOf(body.get("baseUrl"));
        String apiKey = body == null || body.get("apiKey") == null ? "" : String.valueOf(body.get("apiKey"));
        try {
            List<String> models = service.models(baseUrl, apiKey);
            return Map.of("models", models, "count", models.size());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "获取模型列表失败：" + ModelErrors.reason(e));
        }
    }

    /** 查接口余额：body 里可带 baseUrl / apiKey（留空用当前配置）；不支持的接口会报错说明 */
    @PostMapping("/balance")
    public Map<String, Object> balance(@RequestBody(required = false) Map<String, Object> body) {
        String baseUrl = body == null || body.get("baseUrl") == null ? "" : String.valueOf(body.get("baseUrl"));
        String apiKey = body == null || body.get("apiKey") == null ? "" : String.valueOf(body.get("apiKey"));
        try {
            return service.balance(baseUrl, apiKey);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "查询余额失败：" + ModelErrors.reason(e));
        }
    }

    /** 试一下某个模型通不通：body 里带 baseUrl / apiKey / model */
    @PostMapping("/test")
    public Map<String, Object> test(@RequestBody(required = false) Map<String, Object> body) {
        String baseUrl = body == null || body.get("baseUrl") == null ? "" : String.valueOf(body.get("baseUrl"));
        String apiKey = body == null || body.get("apiKey") == null ? "" : String.valueOf(body.get("apiKey"));
        String model = body == null || body.get("model") == null ? "" : String.valueOf(body.get("model"));
        try {
            return service.testModel(baseUrl, apiKey, model);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "测试失败：" + ModelErrors.reason(e));
        }
    }
}
