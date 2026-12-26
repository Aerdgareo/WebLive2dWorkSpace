package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只追加会话事件日志（SessionEvent，参考 DeepSeek Harness「日志即事实」）。
 *
 * 与 history.json 的区别：
 * - history.json 只存最终问答，供下一次请求直接拼 messages；
 * - 本服务按顺序记下每一轮/每一步/每次工具调用与结果，任何发给模型的内容都能从日志重建，
 *   用于轨迹回放、崩溃恢复定位、会话分叉（fork）。
 *
 * 存储：默认 ~/.qingyue/session-events.jsonl，一行一个事件，可用 ai.events.file 改位置。
 */
@Service
public class SessionEventService {

    private static final Logger log = LoggerFactory.getLogger(SessionEventService.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path storeFile;
    private long seq = 0;

    public SessionEventService(@Value("${ai.events.file:}") String storeFileConfig) {
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "session-events.jsonl").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        // 从已有日志的最大序号接着排，重启后序号不回退
        for (JsonNode item : loadAll()) {
            long value = item.path("seq").asLong(0);
            if (value > seq) {
                seq = value;
            }
        }
        log.info("会话事件日志已就绪（{}，已有 {} 条）", storeFile, seq);
    }

    /** 追加一条事件；失败只打日志，绝不影响主对话流程 */
    public synchronized void append(String conversation, String type, Map<String, Object> data) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("seq", ++seq);
        event.put("ts", System.currentTimeMillis());
        event.put("conversation", conversation == null || conversation.isBlank() ? "default" : conversation);
        event.put("type", type);
        event.put("data", data == null ? Map.of() : data);
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = mapper.writeValueAsString(event);
            try (BufferedWriter writer = Files.newBufferedWriter(storeFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                writer.write(line);
                writer.newLine();
            }
        } catch (IOException e) {
            log.warn("会话事件写入失败：{}", e.getMessage());
        }
    }

    /** 读取某个会话最近的事件（limit 条） */
    public synchronized List<Map<String, Object>> recent(String conversation, int limit) {
        List<Map<String, Object>> result = new ArrayList<>();
        int max = Math.max(1, Math.min(1000, limit));
        for (JsonNode node : loadAll()) {
            String conv = node.path("conversation").asText("");
            if (conversation != null && !conversation.isBlank() && !conversation.equals(conv)) {
                continue;
            }
            result.add(toMap(node));
        }
        if (result.size() > max) {
            return new ArrayList<>(result.subList(result.size() - max, result.size()));
        }
        return result;
    }

    /**
     * 会话分叉：把源会话的事件复制成新会话，并追加一条 session/fork 事件。
     * 返回复制的事件条数。
     */
    public synchronized int fork(String fromConversation, String toConversation) {
        String source = fromConversation == null || fromConversation.isBlank() ? "default" : fromConversation;
        String target = toConversation == null || toConversation.isBlank() ? source + "-fork" : toConversation;
        int copied = 0;
        for (JsonNode node : loadAll()) {
            if (!source.equals(node.path("conversation").asText(""))) {
                continue;
            }
            Map<String, Object> data = new LinkedHashMap<>(toMap(node.path("data")));
            append(target, node.path("type").asText("event"), data);
            copied++;
        }
        append(target, "session/fork", Map.of("from", source, "events", copied));
        return copied;
    }

    /** 直接从事件日志重建某个会话的问答消息（不依赖 history.json） */
    public synchronized List<Map<String, Object>> rebuildMessages(String conversation) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (JsonNode node : loadAll()) {
            if (!conversation.equals(node.path("conversation").asText(""))) {
                continue;
            }
            String type = node.path("type").asText("");
            if ("session/reset".equals(type)) {
                messages.clear();
                continue;
            }
            JsonNode data = node.path("data");
            String role = switch (type) {
                case "user/message" -> "user";
                case "assistant/message" -> "assistant";
                default -> "";
            };
            String content = data.path("content").asText("");
            if (!role.isBlank() && !content.isBlank()) {
                messages.add(Map.of("role", role, "content", content));
            }
        }
        return messages;
    }

    private List<JsonNode> loadAll() {
        List<JsonNode> events = new ArrayList<>();
        if (!Files.isRegularFile(storeFile)) {
            return events;
        }
        try {
            for (String line : Files.readAllLines(storeFile, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    events.add(mapper.readTree(line));
                } catch (Exception ignored) {
                    // 忽略半截行（例如进程在写盘瞬间崩溃）
                }
            }
        } catch (IOException e) {
            log.warn("会话事件读取失败：{}", e.getMessage());
        }
        return events;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value.isObject()) {
                result.put(entry.getKey(), toMap(value));
            } else if (value.isNumber()) {
                result.put(entry.getKey(), value.asLong());
            } else if (value.isBoolean()) {
                result.put(entry.getKey(), value.asBoolean());
            } else if (value.isArray()) {
                result.put(entry.getKey(), value.toString());
            } else {
                result.put(entry.getKey(), value.asText(""));
            }
        });
        return result;
    }
}
