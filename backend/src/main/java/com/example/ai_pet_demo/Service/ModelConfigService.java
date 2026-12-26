package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型接口配置：页面上可以改接口地址、密钥、模型名，不用再改 application.properties。
 *
 * 三层取值，从高到低：
 * 1. 页面上保存的值（存在用户目录的 .qingyue/api-config.json，重启后还在）
 * 2. application.properties 里的 spring.ai.openai.* / ai.vision.*
 * 3. 代码里的兜底默认值
 *
 * 视觉模型的地址和密钥留空时沿用主模型的，和原来 ${spring.ai.openai.base-url} 的语义一致。
 */
@Service
public class ModelConfigService {

    /**
     * 辅助模型槽位：给短小杂活用，各自可配一套更便宜/更快的接口，留空则跟随主模型。
     * TITLE / REVIEW 先预留给后续功能，不改现有逻辑。
     */
    public enum Role {
        TAP("tap", "台词生成"),
        SUMMARY("summary", "会话摘要"),
        EXTRACT("extract", "记忆与经验抽取"),
        TITLE("title", "标题生成"),
        REVIEW("review", "安全审查");

        private final String key;
        private final String label;

        Role(String key, String label) {
            this.key = key;
            this.label = label;
        }

        public String key() {
            return key;
        }

        public String label() {
            return label;
        }

        public static Role fromKey(String value) {
            for (Role role : values()) {
                if (role.key.equalsIgnoreCase(value == null ? "" : value.trim())) {
                    return role;
                }
            }
            return null;
        }
    }

    /** 一个模型服务：接口地址 + 密钥 + 模型名 */
    public record Provider(String baseUrl, String apiKey, String model) {

        /** 拼出 OpenAI 兼容的 /chat/completions 地址；用户直接填完整地址时原样使用 */
        public String endpoint() {
            String base = baseUrl == null ? "" : baseUrl.trim();
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            if (base.endsWith("/chat/completions")) {
                return base;
            }
            return base + "/chat/completions";
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("baseUrl", baseUrl);
            map.put("apiKey", apiKey);
            map.put("model", model);
            return map;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ModelConfigService.class);
    private static final int MAX_URL = 300;
    private static final int MAX_KEY = 300;
    private static final int MAX_MODEL = 120;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Path storeFile;
    private final HttpClient http;

    /** application.properties 里的原始值，页面上「恢复默认」和兜底都用它 */
    private final Provider defaultChat;
    private final Provider defaultVision;

    /** 页面上保存过、但还没被清空的覆盖值 */
    private volatile Provider savedChat = new Provider("", "", "");
    private volatile Provider savedVision = new Provider("", "", "");
    /** 辅助模型的配置默认值（application.properties 里的 ai.auxiliary.<role>.*）与页面覆盖值 */
    private final Map<Role, Provider> defaultAux = new EnumMap<>(Role.class);
    private final Map<Role, Provider> savedAux = new EnumMap<>(Role.class);
    /** 识图方式：vision = 先用视觉模型转文字（默认）；main = 主模型直接看图，不再调用视觉模型 */
    private static final String VISION_MODE_VISION = "vision";
    private static final String VISION_MODE_MAIN = "main";
    private final String defaultVisionMode;
    private volatile String savedVisionMode = "";

    public ModelConfigService(@Value("${spring.ai.openai.api-key:}") String apiKey,
                              @Value("${spring.ai.openai.base-url:https://api.deepseek.com}") String baseUrl,
                              @Value("${spring.ai.openai.chat.options.model:deepseek-chat}") String model,
                              @Value("${ai.vision.base-url:}") String visionBaseUrl,
                              @Value("${ai.vision.api-key:}") String visionApiKey,
                              @Value("${ai.vision.model:}") String visionModel,
                              @Value("${ai.vision.mode:vision}") String visionMode,
                              @Value("${ai.config.file:}") String storeFileConfig,
                              HttpClient http,
                              Environment env) {
        this.defaultChat = new Provider(clean(baseUrl), trim(apiKey), trim(model));
        this.defaultVision = new Provider(clean(visionBaseUrl), trim(visionApiKey), trim(visionModel));
        this.defaultVisionMode = normalizeVisionMode(visionMode);
        this.http = http;
        for (Role role : Role.values()) {
            String prefix = "ai.auxiliary." + role.key() + ".";
            defaultAux.put(role, new Provider(clean(env.getProperty(prefix + "base-url", "")),
                    trim(env.getProperty(prefix + "api-key", "")),
                    trim(env.getProperty(prefix + "model", ""))));
            savedAux.put(role, new Provider("", "", ""));
        }

        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "api-config.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    /** 主对话模型（对话流、记忆抽取、定时任务共用） */
    public Provider chat() {
        Provider saved = savedChat;
        return new Provider(
                firstNonBlank(saved.baseUrl(), defaultChat.baseUrl()),
                firstNonBlank(saved.apiKey(), defaultChat.apiKey()),
                firstNonBlank(saved.model(), defaultChat.model()));
    }

    /** 视觉模型：地址/密钥留空时沿用主模型；模型名留空表示没配置 */
    public Provider vision() {
        Provider saved = savedVision;
        Provider c = chat();
        return new Provider(
                firstNonBlank(saved.baseUrl(), inheritVisionDefault(defaultVision.baseUrl(), defaultChat.baseUrl()),
                        c.baseUrl()),
                firstNonBlank(saved.apiKey(), inheritVisionDefault(defaultVision.apiKey(), defaultChat.apiKey()),
                        c.apiKey()),
                firstNonBlank(saved.model(), defaultVision.model()));
    }

    /** 按角色取模型：辅助槽位没单独配的地址/密钥/模型名逐级继承主模型 */
    public Provider forRole(Role role) {
        if (role == null) {
            return chat();
        }
        Provider c = chat();
        Provider saved = savedAux.getOrDefault(role, new Provider("", "", ""));
        Provider def = defaultAux.getOrDefault(role, new Provider("", "", ""));
        return new Provider(
                firstNonBlank(saved.baseUrl(), def.baseUrl(), c.baseUrl()),
                firstNonBlank(saved.apiKey(), def.apiKey(), c.apiKey()),
                firstNonBlank(saved.model(), def.model(), c.model()));
    }

    /** 给页面看的辅助槽位配置 + 默认值（默认值跟随主模型默认配置） */
    public Map<String, Object> auxiliarySnapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Role role : Role.values()) {
            Provider def = defaultAux.getOrDefault(role, new Provider("", "", ""));
            Provider resolvedDefault = new Provider(
                    firstNonBlank(def.baseUrl(), defaultChat.baseUrl()),
                    firstNonBlank(def.apiKey(), defaultChat.apiKey()),
                    firstNonBlank(def.model(), defaultChat.model()));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("label", role.label());
            entry.put("config", forRole(role).toMap());
            entry.put("default", resolvedDefault.toMap());
            result.put(role.key(), entry);
        }
        return result;
    }

    /** 当前识图方式：main = 主模型直接看图，vision = 视觉模型先转成文字 */
    public String visionMode() {
        String mode = normalizeVisionMode(savedVisionMode);
        return mode.isBlank() ? defaultVisionMode : mode;
    }

    /** 主模型识图模式：图片直接随对话发给主模型，不再调用视觉模型描述 */
    public boolean mainVision() {
        return VISION_MODE_MAIN.equals(visionMode());
    }

    /** 给页面看的当前配置 + 默认值 */
    public Map<String, Object> snapshot() {
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("chat", defaultChat.toMap());
        defaults.put("vision", new Provider(
                firstNonBlank(defaultVision.baseUrl(), defaultChat.baseUrl()),
                firstNonBlank(defaultVision.apiKey(), defaultChat.apiKey()),
                defaultVision.model()).toMap());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("chat", chat().toMap());
        result.put("vision", vision().toMap());
        result.put("visionMode", visionMode());
        result.put("defaultVisionMode", defaultVisionMode);
        result.put("auxiliary", auxiliarySnapshot());
        result.put("defaults", defaults);
        result.put("file", storeFile.toString());
        return result;
    }

    /** 保存页面提交的配置；字段留空表示恢复该字段的默认值 */
    public synchronized Map<String, Object> update(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new IllegalArgumentException("配置内容不能为空");
        }
        if (body.containsKey("chat")) {
            Provider chatOverride = readProvider(body.get("chat"));
            validate(chatOverride, "主模型");
            this.savedChat = chatOverride;
        }
        if (body.containsKey("vision")) {
            Provider visionOverride = readProvider(body.get("vision"));
            validate(visionOverride, "视觉模型");
            this.savedVision = visionOverride;
        }
        if (body.containsKey("visionMode")) {
            String raw = trim(text(body.get("visionMode")));
            if (!raw.isEmpty() && !VISION_MODE_MAIN.equals(raw) && !VISION_MODE_VISION.equals(raw)) {
                throw new IllegalArgumentException("识图方式只能是 main（主模型识图）或 vision（视觉模型识图）");
            }
            this.savedVisionMode = raw;
        }
        if (body.containsKey("auxiliary") && body.get("auxiliary") instanceof Map<?, ?> aux) {
            for (Map.Entry<?, ?> entry : aux.entrySet()) {
                Role role = Role.fromKey(String.valueOf(entry.getKey()));
                if (role == null) {
                    continue;
                }
                Provider override = readProvider(entry.getValue());
                validate(override, "辅助模型（" + role.label() + "）");
                savedAux.put(role, override);
            }
        }
        save();
        return snapshot();
    }

    private static String normalizeVisionMode(String value) {
        String mode = value == null ? "" : value.trim().toLowerCase();
        if (VISION_MODE_MAIN.equals(mode)) {
            return VISION_MODE_MAIN;
        }
        if (VISION_MODE_VISION.equals(mode)) {
            return VISION_MODE_VISION;
        }
        return "";
    }

    // ==================== 内部实现 ====================

    /**
     * 从接口拉模型列表（OpenAI 兼容的 GET /models）。
     * 页面上的地址 / 密钥留空时用当前生效的配置，这样刚填完还没保存也能先试试。
     */
    public List<String> models(String baseUrl, String apiKey) throws Exception {
        Provider current = chat();
        String base = firstNonBlank(clean(baseUrl), current.baseUrl());
        String key = firstNonBlank(trim(apiKey), current.apiKey());
        if (base.isBlank()) {
            throw new IllegalArgumentException("先填接口地址，例如 https://api.deepseek.com");
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(modelsEndpoint(base)))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + key)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new IllegalStateException("密钥不被接受（" + response.statusCode() + "）");
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("接口返回 " + response.statusCode());
        }

        JsonNode root = mapper.readTree(response.body());
        JsonNode list = root.path("data");
        if (!list.isArray()) {
            list = root.path("models");
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode node : list) {
            String id = node.isTextual() ? node.asText("") : node.path("id").asText("");
            if (!id.isBlank() && !ids.contains(id)) {
                ids.add(id);
            }
        }
        ids.sort(String.CASE_INSENSITIVE_ORDER);
        return ids;
    }

    /**
     * 查接口余额（DeepSeek 风格的 GET /user/balance，OpenAI 官方接口没有这个端点，会报 404）。
     * baseUrl / apiKey 留空时用当前生效的主模型配置。
     */
    public Map<String, Object> balance(String baseUrl, String apiKey) throws Exception {
        Provider current = chat();
        String base = firstNonBlank(clean(baseUrl), current.baseUrl());
        String key = firstNonBlank(trim(apiKey), current.apiKey());
        if (base.isBlank() || key.isBlank()) {
            throw new IllegalArgumentException("先配置接口地址和 API Key 再查余额");
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(balanceEndpoint(base)))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + key)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 404) {
            throw new IllegalStateException("该接口不支持余额查询（/user/balance 不存在）");
        }
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new IllegalStateException("密钥不被接受（" + response.statusCode() + "）");
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("接口返回 " + response.statusCode() + "：" + brief(response.body()));
        }

        JsonNode root = mapper.readTree(response.body());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("isAvailable", root.path("is_available").asBoolean(true));
        List<Map<String, Object>> balances = new ArrayList<>();
        JsonNode infos = root.path("balance_infos");
        if (infos.isArray()) {
            for (JsonNode info : infos) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("currency", info.path("currency").asText(""));
                item.put("total", info.path("total_balance").asText(""));
                balances.add(item);
            }
        }
        result.put("balances", balances);
        return result;
    }

    /** 接口地址后面补 /user/balance；填了完整 /chat/completions 时先去掉尾巴 */
    private static String balanceEndpoint(String baseUrl) {
        String value = clean(baseUrl);
        if (value.endsWith("/chat/completions")) {
            value = value.substring(0, value.length() - "/chat/completions".length());
        }
        return value + "/user/balance";
    }

    /** 接口地址后面补 /models；填了完整 /chat/completions 时先去掉尾巴 */
    private static String modelsEndpoint(String baseUrl) {
        String value = clean(baseUrl);
        if (value.endsWith("/chat/completions")) {
            value = value.substring(0, value.length() - "/chat/completions".length());
        }
        return value + "/models";
    }

    /** 用指定模型发一句 ping（流式），量首字延迟（页面上的「测试」按钮） */
    public Map<String, Object> testModel(String baseUrl, String apiKey, String model) throws Exception {
        Provider current = chat();
        String base = firstNonBlank(clean(baseUrl), current.baseUrl());
        String key = firstNonBlank(trim(apiKey), current.apiKey());
        String name = firstNonBlank(trim(model), current.model());
        if (base.isBlank() || name.isBlank()) {
            throw new IllegalArgumentException("先填接口地址和模型名");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", name);
        payload.put("stream", true);
        payload.put("max_tokens", 32);
        payload.put("messages", List.of(Map.of("role", "user", "content", "ping，回一个字就行")));

        long start = System.currentTimeMillis();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(chatEndpoint(base)))
                .timeout(Duration.ofSeconds(40))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + key)
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            String body = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new IllegalStateException("接口返回 " + response.statusCode() + "：" + brief(body));
        }

        // 读到第一段正文就算通，读完就断开，不浪费额度
        long first = -1;
        String reply = "";
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    break;
                }
                String piece = mapper.readTree(data)
                        .path("choices").path(0).path("delta").path("content").asText("");
                if (!piece.isBlank()) {
                    first = System.currentTimeMillis() - start;
                    reply = piece.trim();
                    break;
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("ms", first >= 0 ? first : System.currentTimeMillis() - start);
        result.put("model", name);
        result.put("reply", reply.isBlank() ? "（没读到正文，接口是通的）" : reply);
        return result;
    }

    private static String chatEndpoint(String baseUrl) {
        String value = clean(baseUrl);
        if (value.endsWith("/chat/completions")) {
            return value;
        }
        return value + "/chat/completions";
    }

    private static String brief(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").trim();
        return text.length() <= 160 ? text : text.substring(0, 160) + "…";
    }

    private static String inheritVisionDefault(String visionValue, String chatDefault) {
        // ai.vision.base-url / api-key 默认就是 ${spring.ai.openai.*}，
        // 和主模型默认值一样时视为「跟着主模型走」，否则用单独配置的值
        if (visionValue == null || visionValue.isBlank() || visionValue.equals(chatDefault)) {
            return "";
        }
        return visionValue;
    }

    private Provider readProvider(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return new Provider("", "", "");
        }
        return new Provider(
                clean(text(map.get("baseUrl"))),
                trim(text(map.get("apiKey"))),
                trim(text(map.get("model"))));
    }

    private static void validate(Provider provider, String label) {
        String url = provider.baseUrl();
        if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException(label + "的接口地址要以 http:// 或 https:// 开头");
        }
        if (url.length() > MAX_URL) {
            throw new IllegalArgumentException(label + "的接口地址太长");
        }
        if (provider.apiKey().length() > MAX_KEY) {
            throw new IllegalArgumentException(label + "的 API Key 太长");
        }
        if (provider.model().length() > MAX_MODEL) {
            throw new IllegalArgumentException(label + "的模型名太长");
        }
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(storeFile));
            this.savedChat = nodeProvider(root.path("chat"));
            this.savedVision = nodeProvider(root.path("vision"));
            this.savedVisionMode = normalizeVisionMode(root.path("visionMode").asText(""));
            JsonNode aux = root.path("auxiliary");
            if (aux.isObject()) {
                aux.fields().forEachRemaining(entry -> {
                    Role role = Role.fromKey(entry.getKey());
                    if (role != null) {
                        savedAux.put(role, nodeProvider(entry.getValue()));
                    }
                });
            }
        } catch (Exception e) {
            log.warn("模型接口配置读取失败，改用默认值：{}", e.getMessage());
        }
    }

    private static Provider nodeProvider(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new Provider("", "", "");
        }
        return new Provider(
                clean(node.path("baseUrl").asText("")),
                trim(node.path("apiKey").asText("")),
                trim(node.path("model").asText("")));
    }

    private void save() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chat", savedChat.toMap());
        data.put("vision", savedVision.toMap());
        data.put("visionMode", savedVisionMode);
        Map<String, Object> aux = new LinkedHashMap<>();
        for (Role role : Role.values()) {
            aux.put(role.key(), savedAux.getOrDefault(role, new Provider("", "", "")).toMap());
        }
        data.put("auxiliary", aux);
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("配置保存失败：" + e.getMessage());
        }
    }

    /** 去掉首尾空白和末尾斜杠，避免拼出 http://x//chat/completions */
    private static String clean(String value) {
        String text = trim(value);
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
