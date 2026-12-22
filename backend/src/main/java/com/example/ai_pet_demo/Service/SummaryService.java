package com.example.ai_pet_demo.Service;

import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 会话摘要：一段对话聊久了，早期消息会被裁掉，裁掉的部分自动压成一段摘要。
 *
 * 和长期记忆的区别：
 * - 长期记忆记的是「用户这个人」（称呼、偏好、在做的事），跨会话通用
 * - 会话摘要记的是「这次聊到哪了」，只挂在某个会话上，下一轮接在系统提示词后面
 *
 * 存储：~/.qingyue/summaries.json，形如 { "会话id": "摘要内容" }
 */
@Service
public class SummaryService {

    private static final Logger log = LoggerFactory.getLogger(SummaryService.class);

    /** 摘要最大长度，太长反而挤占上下文 */
    private static final int MAX_SUMMARY = 600;
    /** 攒够多少条被裁掉的消息才合并一次，避免每轮都调模型 */
    private static final int PENDING_LIMIT = 6;
    /** 送进模型的新增对话最多多少字 */
    private static final int MAX_INPUT = 6000;

    private static final String SUMMARY_PROMPT = """
            你是对话摘要助手。把「已有摘要」和「新增对话」合并成一段中文摘要，供之后接着聊时回忆上下文。
            要求：
            1. 不超过 400 字，一段话，不要分点、不要寒暄，不要出现「摘要」「以上」这类词。
            2. 保留：用户在做什么、关键结论和决定、待办事项、明确的要求和偏好、提到的重要文件或路径。
            3. 不要编造，不要写清月自己编的内容；没把握的细节宁可不写。
            4. 确实没有有用内容时，只输出：暂无
            """;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final HttpClient http;
    private final ModelConfigService modelConfig;
    private final int maxTokens;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ai-summary");
        thread.setDaemon(true);
        return thread;
    });

    /** 会话 id -> 摘要；读写都在 synchronized(this) 里 */
    private final Map<String, String> summaries = new LinkedHashMap<>();
    /** 会话 id -> 等着被总结的消息 */
    private final Map<String, List<Map<String, Object>>> pending = new ConcurrentHashMap<>();
    /** 正在总结的会话，避免同一个会话重复跑 */
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    private final Path storeFile;

    public SummaryService(ModelConfigService modelConfig,
                          @Value("${ai.max-tokens:8192}") int maxTokens,
                          @Value("${ai.summary.file:}") String storeFileConfig,
                          HttpClient http) {
        this.modelConfig = modelConfig;
        this.maxTokens = maxTokens;
        this.http = http;
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "summaries.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    /** 某个会话的摘要，没有就返回空串 */
    public synchronized String summaryFor(String conversationId) {
        return summaries.getOrDefault(key(conversationId), "");
    }

    /** 新建对话时清掉该会话的摘要 */
    public synchronized void clear(String conversationId) {
        if (summaries.remove(key(conversationId)) != null) {
            save();
        }
        pending.remove(key(conversationId));
    }

    /**
     * 把被裁掉的历史消息交给后台，攒够一批就合并进摘要。
     * 调用方不必等结果，失败只打日志。
     */
    public void summarizeAsync(String conversationId, List<Map<String, Object>> dropped) {
        if (dropped == null || dropped.isEmpty()) {
            return;
        }
        String id = key(conversationId);
        List<Map<String, Object>> buffer = pending.computeIfAbsent(id,
                key -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (buffer) {
            buffer.addAll(dropped);
            if (buffer.size() < PENDING_LIMIT) {
                return;
            }
        }
        if (!running.add(id)) {
            // 上一批还在总结，这批先攒着
            return;
        }
        executor.submit(() -> {
            try {
                List<Map<String, Object>> batch;
                synchronized (buffer) {
                    batch = new ArrayList<>(buffer);
                    buffer.clear();
                }
                if (batch.isEmpty()) {
                    return;
                }
                String text = summarize(summaryFor(id), batch);
                if (!text.isBlank()) {
                    synchronized (this) {
                        summaries.put(id, text);
                        save();
                    }
                }
            } catch (Exception e) {
                log.warn("会话摘要生成失败（{}）：{}", id, ModelErrors.reason(e));
            } finally {
                running.remove(id);
            }
        });
    }

    // ==================== 内部实现 ====================

    /** 调模型把旧摘要和新对话合并成一段 */
    private String summarize(String existing, List<Map<String, Object>> messages) throws Exception {
        StringBuilder dialog = new StringBuilder();
        for (Map<String, Object> message : messages) {
            String role = "assistant".equals(String.valueOf(message.get("role"))) ? "清月" : "用户";
            String text = String.valueOf(message.get("content"));
            if (text == null || text.isBlank()) {
                continue;
            }
            dialog.append(role).append("：").append(text).append("\n");
            if (dialog.length() > MAX_INPUT) {
                break;
            }
        }

        ModelConfigService.Provider provider = modelConfig.chat();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", Math.min(maxTokens, 1024));
        payload.put("messages", List.of(
                Map.of("role", "system", "content", SUMMARY_PROMPT),
                Map.of("role", "user", "content",
                        "已有摘要：\n" + (existing == null || existing.isBlank() ? "（无）" : existing)
                                + "\n\n新增对话：\n" + dialog)
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("模型服务返回 " + response.statusCode());
        }
        String content = mapper.readTree(response.body())
                .path("choices").path(0).path("message").path("content").asText("").trim();
        if (content.isBlank() || content.contains("暂无")) {
            return "";
        }
        return content.length() <= MAX_SUMMARY ? content : content.substring(0, MAX_SUMMARY);
    }

    private static String key(String conversationId) {
        return conversationId == null || conversationId.isBlank() ? "default" : conversationId.trim();
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            Map<String, String> saved = mapper.readValue(Files.readString(storeFile, StandardCharsets.UTF_8),
                    new TypeReference<LinkedHashMap<String, String>>() {
                    });
            summaries.putAll(saved);
            log.info("已加载 {} 个会话摘要（{}）", summaries.size(), storeFile);
        } catch (Exception e) {
            log.warn("会话摘要读取失败：{}", e.getMessage());
        }
    }

    private void save() {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(summaries), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("会话摘要保存失败：{}", e.getMessage());
        }
    }
}
