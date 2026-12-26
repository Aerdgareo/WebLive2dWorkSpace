package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.ai_pet_demo.util.ModelErrors;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * 辅助模型的统一调用入口：台词、摘要、记忆/经验抽取这类短小杂活按角色选模型，
 * 不和主对话抢同一套推理配置。
 *
 * 两条保险：
 * - 辅助槽位留空时自动跟随主模型；单独配了辅助模型却报错/超时，自动回退主模型再试一次；
 * - 用信号量把辅助并发压在 3 以内，避免后台抽取和摘要把主对话的连接占满。
 */
@Service
public class AuxModelService {

    private static final Logger log = LoggerFactory.getLogger(AuxModelService.class);
    private static final int MAX_CONCURRENT = 3;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT, true);
    private final ModelConfigService modelConfig;
    private final HttpClient http;

    public AuxModelService(ModelConfigService modelConfig, HttpClient http) {
        this.modelConfig = modelConfig;
        this.http = http;
    }

    /**
     * 非流式地要一段文本；返回模型原文（可能为空），由调用方决定怎么解析。
     * reasoningEffort 传空串表示不向接口发送该字段（部分兼容接口不认）。
     */
    public String complete(ModelConfigService.Role role, String system, String user,
                           int maxTokens, String reasoningEffort, Duration timeout) throws Exception {
        ModelConfigService.Provider chosen = modelConfig.forRole(role);
        ModelConfigService.Provider main = modelConfig.chat();
        boolean canFallback = !same(chosen, main);

        slots.acquire();
        try {
            try {
                return call(chosen, system, user, maxTokens, reasoningEffort, timeout);
            } catch (Exception e) {
                if (!canFallback) {
                    throw e;
                }
                log.warn("辅助模型（{}）调用失败，回退主模型：{}", role.key(), ModelErrors.reason(e));
                return call(main, system, user, maxTokens, reasoningEffort, timeout);
            }
        } finally {
            slots.release();
        }
    }

    private String call(ModelConfigService.Provider provider, String system, String user,
                        int maxTokens, String reasoningEffort, Duration timeout) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", maxTokens);
        if (reasoningEffort != null && !reasoningEffort.isBlank()) {
            payload.put("reasoning_effort", reasoningEffort);
        }
        payload.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(timeout)
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            String body = response.body() == null ? "" : response.body().replaceAll("\\s+", " ").trim();
            throw new IllegalStateException("模型服务返回 " + response.statusCode()
                    + (body.isEmpty() ? "" : "：" + (body.length() <= 160 ? body : body.substring(0, 160) + "…")));
        }
        JsonNode root = mapper.readTree(response.body());
        return root.path("choices").path(0).path("message").path("content").asText("");
    }

    private static boolean same(ModelConfigService.Provider a, ModelConfigService.Provider b) {
        return a.model().equals(b.model())
                && a.apiKey().equals(b.apiKey())
                && a.endpoint().equals(b.endpoint());
    }
}
