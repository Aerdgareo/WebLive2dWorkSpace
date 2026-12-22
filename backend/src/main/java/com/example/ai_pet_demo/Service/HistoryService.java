package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对话历史持久化：刷新页面或重启后端以后，清月还接得上上次的话题。
 *
 * 存储：默认 ~/.qingyue/history.json，可用 ai.history.file 改位置；
 * 结构是 {会话名: [{role, content}]}，只存文字，不存思考过程和工具调用。
 */
@Service
public class HistoryService {

    private static final Logger log = LoggerFactory.getLogger(HistoryService.class);

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Path storeFile;

    public HistoryService(@Value("${ai.history.file:}") String storeFileConfig) {
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "history.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
    }

    /** 启动时读回上次的对话：会话名 -> messages */
    public synchronized Map<String, List<Map<String, Object>>> load() {
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        if (!Files.isRegularFile(storeFile)) {
            return result;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(storeFile, StandardCharsets.UTF_8));
            root.fields().forEachRemaining(entry -> {
                List<Map<String, Object>> messages = new ArrayList<>();
                for (JsonNode item : entry.getValue()) {
                    String role = item.path("role").asText("");
                    String content = item.path("content").asText("");
                    if (role.isBlank() || content.isBlank()) {
                        continue;
                    }
                    messages.add(Map.of("role", role, "content", content));
                }
                if (!messages.isEmpty()) {
                    result.put(entry.getKey(), messages);
                }
            });
            log.info("已加载 {} 个会话的历史对话（{}）", result.size(), storeFile);
        } catch (Exception e) {
            log.warn("历史对话文件读取失败：{}", e.getMessage());
        }
        return result;
    }

    /** 会话有变化时整体重写一次；文件很小，不用做增量 */
    public synchronized void save(Map<String, List<Map<String, Object>>> histories) {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            mapper.writeValue(storeFile.toFile(), histories);
        } catch (Exception e) {
            log.warn("历史对话保存失败：{}", e.getMessage());
        }
    }
}
