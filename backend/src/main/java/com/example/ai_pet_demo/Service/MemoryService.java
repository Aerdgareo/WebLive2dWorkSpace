package com.example.ai_pet_demo.Service;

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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 长期记忆与用户画像。
 *
 * 存储：写在用户目录的 .qingyue/memory.json，后端重启后还在。
 * 结构：{ "work": { "profile": { "称呼": "小明" }, "memories": [ … ] },
 *        "pet":  { "profile": { … }, "memories": [ … ] } }
 *
 * 「工作对话」和「与清月聊天」各存一份，互不串台：在工作里聊的事情不会跑到看板娘那边，
 * 反之亦然。旧版本的扁平结构（顶层直接是 profile / memories）会被迁移成两份相同的初始记忆。
 *
 * 两件事：
 * - 对话开始前：contextFor() 把当前模式的画像和记忆拼进系统提示词
 * - 对话结束后：learn() 让模型抽 1~3 条值得长期记住的事实，去重合并后存下来
 */
@Service
public class MemoryService {

    /** 一条长期记忆 */
    public record MemoryItem(String id, String text, long createdAt) {
    }

    /** 一个模式下的记忆库 */
    private static final class Store {
        private final LinkedHashMap<String, String> profile = new LinkedHashMap<>();
        private final LinkedList<MemoryItem> memories = new LinkedList<>();
    }

    private static final Logger log = LoggerFactory.getLogger(MemoryService.class);

    private static final List<String> SCOPES = List.of("work", "pet");
    private static final int MAX_MEMORIES = 200;
    private static final int MAX_TEXT = 80;
    private static final int MAX_PROFILE_KEYS = 10;
    private static final int MAX_PROFILE_VALUE = 60;
    private static final int CONTEXT_LIMIT = 8;

    private static final String LEARN_PROMPT = """
            你负责从「用户」和「清月」的一轮对话里，挑出值得长期记住的信息。
            只记用户本人稳定、以后还用得上的信息：怎么称呼他、身份职业、长期偏好、正在做的重要事情、明确要求记住的事。
            不要记：一次性的闲聊、当时的情绪、清月自己说过的话、临时任务的步骤、密码密钥等敏感信息、能从提问本身推出的东西。
            只输出 JSON，不要代码块、不要解释，格式：
            {"profile":{"称呼":"小明","偏好":"喜欢简洁的回答"},"memories":["用户在做软件设计大赛的作品","用户常用 PowerShell"]}
            profile 的键只能用：称呼、身份、偏好、正在做、其他；值是简短中文短语（不超过 40 字），没有就省略该键。
            memories 最多 3 条，每条不超过 60 字，用第三人称陈述用户。
            没有值得记的就输出 {"profile":{},"memories":[]}。
            """;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final HttpClient http;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "ai-memory-learn");
        thread.setDaemon(true);
        return thread;
    });

    /** 模式 -> 记忆库；固定只有 work / pet 两个键 */
    private final Map<String, Store> stores = new LinkedHashMap<>();
    private final Path storeFile;
    private final ModelConfigService modelConfig;

    public MemoryService(ModelConfigService modelConfig,
                         @Value("${ai.memory.file:}") String storeFileConfig,
                         HttpClient http) {
        this.modelConfig = modelConfig;
        this.http = http;
        for (String scope : SCOPES) {
            stores.put(scope, new Store());
        }

        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "memory.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    /** 给页面看的完整快照（只含指定模式） */
    public synchronized Map<String, Object> list(String scope) {
        Store store = store(scope);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("profile", new LinkedHashMap<>(store.profile));
        result.put("memories", new ArrayList<>(store.memories));
        return result;
    }

    public synchronized void delete(String scope, String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        if (store(scope).memories.removeIf(item -> id.equals(item.id()))) {
            save();
        }
    }

    /** 一键清空某个模式：画像和记忆都清掉，另一个模式不受影响 */
    public synchronized void clear(String scope) {
        Store store = store(scope);
        store.profile.clear();
        store.memories.clear();
        save();
    }

    /** 新增 / 修改 / 删除画像项；值为空表示删掉这一项 */
    public synchronized void updateProfile(String scope, Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            return;
        }
        Store store = store(scope);
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            String key = cut(trim(entry.getKey()), 12);
            if (key.isEmpty()) {
                continue;
            }
            String value = cut(trim(entry.getValue() == null ? "" : String.valueOf(entry.getValue())),
                    MAX_PROFILE_VALUE);
            if (value.isEmpty()) {
                store.profile.remove(key);
                continue;
            }
            if (!store.profile.containsKey(key) && store.profile.size() >= MAX_PROFILE_KEYS) {
                continue;
            }
            store.profile.put(key, value);
        }
        save();
    }

    /**
     * 拼进系统提示词的「关于用户」段落；没有任何记忆时返回空字符串。
     * 只读当前模式的记忆库，另一模式记得的东西不会出现在这里。
     */
    public synchronized String contextFor(String scope, String userMessage) {
        Store store = store(scope);
        if (store.profile.isEmpty() && store.memories.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder("关于用户（长期记忆；合适时自然地用上，不要刻意提起或复述）：\n");
        for (Map.Entry<String, String> entry : store.profile.entrySet()) {
            text.append("- ").append(entry.getKey()).append("：").append(entry.getValue()).append('\n');
        }
        List<MemoryItem> picked = pick(new ArrayList<>(store.memories), userMessage, CONTEXT_LIMIT);
        if (!picked.isEmpty()) {
            text.append("用户以前提过：\n");
            for (MemoryItem item : picked) {
                text.append("- ").append(item.text()).append('\n');
            }
        }
        return text.toString().trim();
    }

    /** 对话结束后异步学习；失败只记日志，绝不影响对话本身 */
    public void learn(String scope, String userText, String answer) {
        if (userText == null || userText.isBlank()) {
            return;
        }
        String target = "pet".equals(scope) ? "pet" : "work";
        String question = userText;
        String reply = answer == null ? "" : answer;
        executor.submit(() -> {
            try {
                JsonNode root = parseJson(askModel(question, reply));
                if (root != null) {
                    merge(target, root);
                }
            } catch (Exception e) {
                log.debug("记忆抽取失败：{}", e.getMessage());
            }
        });
    }

    // ==================== 调用模型 ====================

    private String askModel(String question, String answer) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();
        String user = "用户说：" + cut(trim(question), 600)
                + "\n清月答：" + cut(trim(answer), 400);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", 1200);
        payload.put("reasoning_effort", "low");
        payload.put("messages", List.of(
                Map.of("role", "system", "content", LEARN_PROMPT),
                Map.of("role", "user", "content", user)
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofSeconds(60))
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
        JsonNode root = mapper.readTree(response.body());
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        if (content.isBlank()) {
            throw new IllegalStateException("模型没有返回内容");
        }
        return content;
    }

    /** 模型有时会裹一层 ``` 或前后加话，这里只取最外层的 {...} */
    private JsonNode parseJson(String raw) {
        if (raw == null) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return mapper.readTree(raw.substring(start, end + 1));
        } catch (Exception e) {
            log.debug("记忆 JSON 解析失败：{}", e.getMessage());
            return null;
        }
    }

    private synchronized void merge(String scope, JsonNode root) {
        Store store = store(scope);
        boolean changed = false;

        JsonNode profileNode = root.path("profile");
        if (profileNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = profileNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = cut(trim(entry.getKey()), 12);
                String value = cut(trim(entry.getValue().asText("")), MAX_PROFILE_VALUE);
                if (key.isEmpty() || value.isEmpty()) {
                    continue;
                }
                if (!store.profile.containsKey(key) && store.profile.size() >= MAX_PROFILE_KEYS) {
                    continue;
                }
                if (!value.equals(store.profile.get(key))) {
                    store.profile.put(key, value);
                    changed = true;
                }
            }
        }

        JsonNode memoriesNode = root.path("memories");
        if (memoriesNode.isArray()) {
            for (JsonNode node : memoriesNode) {
                String text = cut(trim(node.asText("")), MAX_TEXT);
                if (text.isEmpty() || known(store, text)) {
                    continue;
                }
                store.memories.addLast(new MemoryItem(newId(), text, System.currentTimeMillis()));
                changed = true;
            }
            while (store.memories.size() > MAX_MEMORIES) {
                store.memories.removeFirst();
            }
        }

        if (changed) {
            save();
            log.info("长期记忆已更新（{}）：画像 {} 项，记忆 {} 条", scope,
                    store.profile.size(), store.memories.size());
        }
    }

    // ==================== 挑选与去重 ====================

    private record Scored(MemoryItem item, int score) {
    }

    private List<MemoryItem> pick(List<MemoryItem> all, String message, int limit) {
        Set<String> grams = grams(message);
        List<Scored> scored = new ArrayList<>(all.size());
        for (MemoryItem item : all) {
            int score = 0;
            for (String gram : grams) {
                if (item.text().contains(gram)) {
                    score++;
                }
            }
            scored.add(new Scored(item, score));
        }
        scored.sort((a, b) -> Integer.compare(b.score(), a.score()));

        List<MemoryItem> result = new ArrayList<>();
        for (Scored item : scored) {
            if (result.size() >= limit) {
                break;
            }
            if (item.score() > 0) {
                result.add(item.item());
            }
        }
        if (result.isEmpty()) {
            // 关键词没命中就带上最近的几条，至少让清月知道用户是谁
            for (int i = all.size() - 1; i >= 0 && result.size() < 5; i--) {
                result.add(all.get(i));
            }
        }
        return result;
    }

    /** 中文按两字切片、英文数字按词切，用来粗略判断「说的是同一件事」 */
    private static Set<String> grams(String text) {
        Set<String> result = new HashSet<>();
        if (text == null || text.isBlank()) {
            return result;
        }
        String clean = text.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》【】…—·]+", " ").trim();
        for (String part : clean.split(" ")) {
            if (part.isEmpty()) {
                continue;
            }
            if (part.length() <= 2) {
                result.add(part);
                continue;
            }
            for (int i = 0; i + 2 <= part.length(); i++) {
                result.add(part.substring(i, i + 2));
            }
        }
        return result;
    }

    private boolean known(Store store, String text) {
        String key = normalize(text);
        if (key.isEmpty()) {
            return true;
        }
        for (MemoryItem item : store.memories) {
            String other = normalize(item.text());
            if (other.equals(key) || other.contains(key) || key.contains(other)) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        return text == null ? "" : text.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》【】…—·]+", "").toLowerCase();
    }

    // ==================== 存取 ====================

    private Store store(String scope) {
        String key = "pet".equals(scope) ? "pet" : "work";
        Store store = stores.get(key);
        if (store == null) {
            store = new Store();
            stores.put(key, store);
        }
        return store;
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(storeFile, StandardCharsets.UTF_8));
            boolean legacy = root.has("profile") || root.has("memories");
            if (legacy) {
                // 旧版是所有对话共用一份记忆，迁移时两边各留一份，之后才各写各的
                for (String scope : SCOPES) {
                    readInto(root, store(scope));
                }
            }
            for (String scope : SCOPES) {
                JsonNode node = root.path(scope);
                if (node.isObject()) {
                    readInto(node, store(scope));
                }
            }
            for (String scope : SCOPES) {
                Store store = store(scope);
                log.info("已加载长期记忆（{}）：画像 {} 项，记忆 {} 条（{}）", scope,
                        store.profile.size(), store.memories.size(), storeFile);
            }
            if (legacy) {
                save();
            }
        } catch (Exception e) {
            log.warn("记忆文件读取失败：{}", e.getMessage());
        }
    }

    private void readInto(JsonNode root, Store store) {
        JsonNode profileNode = root.path("profile");
        if (profileNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = profileNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String value = trim(entry.getValue().asText(""));
                if (!entry.getKey().isBlank() && !value.isEmpty()) {
                    store.profile.putIfAbsent(entry.getKey(), value);
                }
            }
        }
        JsonNode memoriesNode = root.path("memories");
        if (memoriesNode.isArray()) {
            for (JsonNode node : memoriesNode) {
                String text = trim(node.path("text").asText(""));
                if (text.isEmpty()) {
                    continue;
                }
                String id = trim(node.path("id").asText(""));
                store.memories.addLast(new MemoryItem(
                        id.isEmpty() ? newId() : id,
                        text,
                        node.path("createdAt").asLong(System.currentTimeMillis())));
            }
        }
    }

    private synchronized void save() {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            for (String scope : SCOPES) {
                Store store = store(scope);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("profile", new LinkedHashMap<>(store.profile));
                item.put("memories", new ArrayList<>(store.memories));
                root.put(scope, item);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(root), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("记忆保存失败：{}", e.getMessage());
        }
    }

    // ==================== 小工具 ====================

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
