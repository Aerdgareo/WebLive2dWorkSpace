package com.example.ai_pet_demo.Service;

import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 做事经验：把「干完一件事之后总结出的做法」攒起来，下次遇到同类任务先参考。
 *
 * 三类记忆的分工：
 * - 用户画像 / 长期记忆：用户是什么样的人，跨会话通用
 * - 会话摘要：这次聊到哪了，只属于一条对话
 * - 做事经验：这类事该怎么做、哪个坑别再踩，跨会话通用，按关键词挑相关的带上
 *
 * 存储：~/.qingyue/experiences.json，形如
 * [ { "id": "a1b2c3d4", "tag": "文件整理", "text": "批量改名前先列清单", "createdAt": 1750000000000 } ]
 */
@Service
public class ExperienceService {

    /** 一条经验 */
    public record Experience(String id, String tag, String text, long createdAt) {
    }

    private static final Logger log = LoggerFactory.getLogger(ExperienceService.class);

    private static final int MAX_ITEMS = 100;
    private static final int MAX_TEXT = 120;
    private static final int MAX_TAG = 10;
    private static final int CONTEXT_LIMIT = 3;

    private static final String LEARN_PROMPT = """
            你负责从一轮「用户提需求 + 清月动手干完」的对话里，提炼以后还用得上的做事经验。
            只写可复用的做法或教训：这类事该按什么顺序做、哪个办法有效、哪个坑要避开、用户明确纠正过的做法。
            不要写：这一次具体做出了什么、临时数据、文件正文、寒暄、密码密钥、只跟这个人有关的偏好。
            用一句话说清「做什么事 → 用什么办法」，30~80 字，不要分点。
            只输出 JSON，不要代码块、不要解释，格式：
            {"experiences":[{"tag":"文件整理","text":"批量改名前先列出清单再执行，避免改错名字"}]}
            tag 是不超过 6 个字的中文分类，例如：文件整理、写代码、查资料、定时任务。
            没有值得留下的就输出 {"experiences":[]}。最多 2 条。
            """;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final HttpClient http;
    private final ModelConfigService modelConfig;
    private final int maxTokens;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ai-experience-learn");
        thread.setDaemon(true);
        return thread;
    });

    /** 按加入顺序保存，所有读写都在 synchronized(this) 里 */
    private final LinkedList<Experience> items = new LinkedList<>();
    private final Path storeFile;

    public ExperienceService(ModelConfigService modelConfig,
                             @Value("${ai.max-tokens:8192}") int maxTokens,
                             @Value("${ai.experience.file:}") String storeFileConfig,
                             HttpClient http) {
        this.modelConfig = modelConfig;
        this.maxTokens = maxTokens;
        this.http = http;
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "experiences.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    public synchronized List<Experience> list() {
        return new ArrayList<>(items);
    }

    /** 手动加一条；文字重复时直接返回已有的那条 */
    public synchronized Experience add(String text, String tag) {
        String value = clean(text);
        if (value.isBlank()) {
            throw new IllegalArgumentException("经验内容不能为空");
        }
        if (value.length() > MAX_TEXT) {
            value = value.substring(0, MAX_TEXT);
        }
        for (Experience item : items) {
            if (similar(item.text(), value)) {
                return item;
            }
        }
        if (items.size() >= MAX_ITEMS) {
            items.removeFirst();
        }
        Experience item = new Experience(newId(), cleanTag(tag), value, System.currentTimeMillis());
        items.addLast(item);
        save();
        return item;
    }

    public synchronized void delete(String id) {
        items.removeIf(item -> item.id().equals(id));
        save();
    }

    /** 挑几条跟这次提问沾边的经验，拼进系统提示词 */
    public synchronized String contextFor(String query) {
        if (items.isEmpty()) {
            return "";
        }
        Set<String> queryPairs = pairs(query);
        List<Experience> picked = new ArrayList<>();
        if (queryPairs.isEmpty()) {
            // 提问太短没法匹配，就带最近两条
            for (int i = Math.max(0, items.size() - 2); i < items.size(); i++) {
                picked.add(items.get(i));
            }
        } else {
            List<int[]> scores = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                Experience item = items.get(i);
                int score = score(queryPairs, item);
                if (score > 0) {
                    scores.add(new int[]{i, score});
                }
            }
            scores.sort((a, b) -> b[1] - a[1]);
            for (int i = 0; i < scores.size() && picked.size() < CONTEXT_LIMIT; i++) {
                picked.add(items.get(scores.get(i)[0]));
            }
        }
        if (picked.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n以往做类似事情攒下的经验（供参考，不一定适用）：");
        for (Experience item : picked) {
            sb.append("\n- ");
            if (!item.tag().isBlank()) {
                sb.append("[").append(item.tag()).append("] ");
            }
            sb.append(item.text());
        }
        return sb.toString();
    }

    /**
     * 后台提炼经验：只在真的动了手（调过工具）的回合里跑，闲聊不浪费一次请求。
     */
    public void learnAsync(String question, String answer) {
        if (answer == null || answer.isBlank()) {
            return;
        }
        executor.submit(() -> {
            try {
                for (Experience item : askModel(question, answer)) {
                    add(item.text(), item.tag());
                }
            } catch (Exception e) {
                log.warn("做事经验提炼失败：{}", ModelErrors.reason(e));
            }
        });
    }

    // ==================== 内部实现 ====================

    private List<Experience> askModel(String question, String answer) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();
        String dialog = "用户：\n" + cut(question, 1500) + "\n\n清月的处理：\n" + cut(answer, 2500);
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", Math.min(maxTokens, 800));
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", LEARN_PROMPT));
        String existing = existingText();
        if (!existing.isBlank()) {
            messages.add(Map.of("role", "user", "content",
                    "已经记下的经验（不要重复）：\n" + existing + "\n\n这一轮对话：\n" + dialog));
        } else {
            messages.add(Map.of("role", "user", "content", "这一轮对话：\n" + dialog));
        }
        payload.put("messages", messages);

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
                .path("choices").path(0).path("message").path("content").asText("")
                .replace("```json", "").replace("```", "").trim();

        List<Experience> result = new ArrayList<>();
        JsonNode root = mapper.readTree(content);
        for (JsonNode node : root.path("experiences")) {
            String text = clean(node.path("text").asText(""));
            if (text.isBlank()) {
                continue;
            }
            result.add(new Experience(newId(), cleanTag(node.path("tag").asText("")), text, System.currentTimeMillis()));
            if (result.size() >= 2) {
                break;
            }
        }
        return result;
    }

    /** 已记下的经验拼成一段，让模型别重复 */
    private synchronized String existingText() {
        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, items.size() - 12);
        for (int i = start; i < items.size(); i++) {
            sb.append("- ").append(items.get(i).text()).append("\n");
        }
        return sb.toString().trim();
    }

    /** 用二元字片段算相关度，够用又不依赖分词 */
    private static int score(Set<String> queryPairs, Experience item) {
        int hit = 0;
        Set<String> pairs = pairs(item.text() + item.tag());
        for (String pair : queryPairs) {
            if (pairs.contains(pair)) {
                hit++;
            }
        }
        return hit;
    }

    private static Set<String> pairs(String text) {
        Set<String> result = new HashSet<>();
        String value = text == null ? "" : text.replaceAll("[\\p{Punct}\\s]", "");
        for (int i = 0; i + 1 < value.length(); i++) {
            result.add(value.substring(i, i + 2));
        }
        return result;
    }

    /** 两条经验是否说的同一件事：二元片段重合度过半就算重复 */
    private static boolean similar(String left, String right) {
        Set<String> a = pairs(left);
        Set<String> b = pairs(right);
        if (a.isEmpty() || b.isEmpty()) {
            return left.equals(right);
        }
        int hit = 0;
        for (String pair : a) {
            if (b.contains(pair)) {
                hit++;
            }
        }
        return hit * 2 >= Math.min(a.size(), b.size());
    }

    private static String clean(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    private static String cleanTag(String tag) {
        String value = clean(tag);
        if (value.length() > MAX_TAG) {
            value = value.substring(0, MAX_TAG);
        }
        return value;
    }

    private static String cut(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            List<Experience> saved = mapper.readValue(Files.readString(storeFile, StandardCharsets.UTF_8),
                    mapper.getTypeFactory().constructCollectionType(List.class, Experience.class));
            items.addAll(saved);
            log.info("已加载 {} 条做事经验（{}）", items.size(), storeFile);
        } catch (Exception e) {
            log.warn("做事经验读取失败：{}", e.getMessage());
        }
    }

    private void save() {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(new ArrayList<>(items)),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("做事经验保存失败：{}", e.getMessage());
        }
    }
}
