package com.example.ai_pet_demo.Service;

import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 图片识别：把用户上传的图片交给支持视觉的模型，转成一段文字描述。
 *
 * 主对话模型（DeepSeek）看不了图片，所以这里单独走一个可配置的视觉模型：
 * 页面「API 设置」里填的视觉模型地址 / 密钥 / 模型名（留空则沿用主模型）；
 * model 留空时直接提示「未配置视觉模型」，不让请求发出去。
 */
@Service
public class VisionService {

    /** 允许的图片后缀；微信截图之类转出来的 webp 也一起放行 */
    private static final Set<String> EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp", "gif", "bmp");
    private static final long MAX_BYTES = 10L * 1024 * 1024;

    private static final String PROMPT = """
            请用中文描述这张图片里对聊天有用的信息：
            1. 先一句话说清这是什么（例如截图、照片、表格、报错信息）。
            2. 图中出现的文字尽量逐字抄下来，尤其是报错、数字、代码、按钮名称。
            3. 如果是界面截图，说明这是什么页面、有哪些关键选项。
            只输出描述本身，不要寒暄，也不要问问题；看不清的地方就说看不清，不要编造。
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;
    /** 视觉模型的地址/密钥/模型名由页面配置，每次识别前现取 */
    private final ModelConfigService modelConfig;
    private final int maxTokens;

    public VisionService(HttpClient http,
                         ModelConfigService modelConfig,
                         @Value("${ai.vision.max-tokens:1024}") int maxTokens) {
        this.http = http;
        this.modelConfig = modelConfig;
        this.maxTokens = maxTokens;
    }

    /** 当前用的视觉模型名，页面上用于提示 */
    public String modelName() {
        return modelConfig.vision().model();
    }

    /** 主模型名（主模型识图模式下生图/看图都靠它） */
    public String chatModelName() {
        return modelConfig.chat().model();
    }

    /** 当前识图方式：main = 主模型识图；vision = 视觉模型识图 */
    public String visionMode() {
        return modelConfig.visionMode();
    }

    /** 图片相关功能是否可用：主模型识图看主模型，视觉模型识图看视觉模型 */
    public boolean ready() {
        return modelConfig.mainVision() ? !modelConfig.chat().model().isBlank() : !modelConfig.vision().model().isBlank();
    }

    /** 识别一张图片，返回给前端展示的一段文字描述 */
    public Map<String, Object> describe(MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("图片是空的，换一张试试");
        }
        String name = file.getOriginalFilename() == null ? "图片" : file.getOriginalFilename();
        return describeImage(file.getBytes(), name);
    }

    /** 识别一张已经拿到字节的图片（比如本机截屏），返回描述 */
    public Map<String, Object> describeImage(byte[] data, String name) throws Exception {
        ModelConfigService.Provider provider = modelConfig.vision();
        String ext = extension(name);
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("图片是空的，换一张试试");
        }
        if (modelConfig.mainVision()) {
            throw new IllegalArgumentException("当前是「主模型识图」模式：图片会直接随对话发给主模型，不需要调用视觉模型；如需文字描述请到「API 设置」切换成「视觉模型识图」");
        }
        if (!EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("只支持图片格式：png / jpg / webp / gif / bmp");
        }
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("图片不能超过 10MB，先压缩一下再发");
        }
        if (provider.model().isBlank()) {
            throw new IllegalArgumentException("未配置视觉模型：请在页面右上角的「API 设置」里填写视觉模型（例如 qwen-vl-plus）");
        }

        String mime = mime(ext);
        String dataUrl = "data:" + mime + ";base64,"
                + Base64.getEncoder().encodeToString(data);

        Map<String, Object> image = new LinkedHashMap<>();
        image.put("type", "image_url");
        image.put("image_url", Map.of("url", dataUrl));
        Map<String, Object> text = Map.of("type", "text", "text", PROMPT);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", maxTokens);
        payload.put("messages", List.of(Map.of("role", "user", "content", List.of(text, image))));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // 密钥不对时服务端会提前回 401 并断开连接，传大一点的图就只剩 RST_STREAM 这种看不懂的字
            throw new IllegalStateException(
                    "视觉模型接口中途断开了：先确认「API 设置」里的密钥能用，换一张小一点的图再试", e);
        }
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw new IllegalStateException(
                    "视觉模型密钥不被接受（" + response.statusCode() + "）：去「API 设置」→「视觉模型」换一个能用的密钥");
        }
        if (response.statusCode() != 200) {
            String body = response.body() == null ? "" : response.body().strip();
            throw new IllegalStateException("视觉模型返回 " + response.statusCode() + "：" + shorten(body));
        }

        JsonNode root = mapper.readTree(response.body());
        String description = root.path("choices").path(0).path("message").path("content").asText("").trim();
        if (description.isBlank()) {
            throw new IllegalStateException("视觉模型没有返回内容（" + modelName() + "）");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("description", description);
        result.put("model", provider.model());
        return result;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String mime(String ext) {
        return switch (ext) {
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            default -> "image/jpeg";
        };
    }

    private static String shorten(String text) {
        String single = text.replaceAll("\\s+", " ").trim();
        return single.length() <= 160 ? single : single.substring(0, 160) + "…";
    }

    /** 供控制器统一换算成友好文案 */
    public static String reason(Exception e) {
        return ModelErrors.reason(e);
    }
}
