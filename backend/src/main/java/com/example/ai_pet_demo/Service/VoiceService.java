package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 语音的合成与识别，都交给本地已经跑着的服务：
 * - 合成：GPT-SoVITS 的 api_v2.py（GET /tts，返回 wav 字节）
 * - 识别：WhisperX 便携包里的本地识别服务（POST /asr，返回 {"text": "..."}）
 *
 * 地址、参考音频、语言都由页面「API 设置 → 语音」现改现用，这里每次请求前现取。
 */
@Service
public class VoiceService {

    /** 一次合成结果：音频字节 + 这次用的情绪（没用情绪切换时为空串） */
    public record Result(byte[] audio, String emotion) {
    }

    /**
     * 一次流式合成结果：上游的音频流 + 这次用的情绪。
     * 流不缓冲：第一个块就是 WAV 头，之后是连续的 16-bit PCM，调用方边读边写就行。
     */
    public record Stream(InputStream audio, String emotion) {
    }

    /** 选完参考音频、截好句子的那份参数，整段合成和流式合成共用 */
    private record Plan(String say, String refAudio, String promptText, String emotion,
                        VoiceConfigService.EmotionParams tune, List<String> auxAudio) {
    }

    /** 一次最多读这么多字，太长的一句话截断，免得合成等太久 */
    private static final int MAX_TTS_CHARS = 300;
    private static final long MAX_AUDIO_BYTES = 20L * 1024 * 1024;
    /** 出错时最多读这么多字节的错误体，够拼一句人话了 */
    private static final int MAX_ERROR_BYTES = 8192;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;
    private final VoiceConfigService config;
    private final EmotionService emotionService;

    public VoiceService(HttpClient http, VoiceConfigService config, EmotionService emotionService) {
        this.http = http;
        this.config = config;
        this.emotionService = emotionService;
    }

    /**
     * 把一句话合成成 wav 字节。
     * emotion 是页面上从回复里解析出来的情绪标签，可能为空；为空时按正文走本地规则。
     */
    public Result synthesize(String text, String emotion) throws Exception {
        VoiceConfigService.Voice voice = config.voice();
        Plan plan = plan(voice, text, emotion);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ttsUrl(voice, plan, "false")))
                .timeout(Duration.ofMinutes(3))
                .header("Accept", "audio/wav, application/json")
                .GET()
                .build();

        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        String type = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (response.statusCode() != 200) {
            throw new IllegalStateException("语音合成服务返回 " + response.statusCode() + "："
                    + message(response.body(), type));
        }
        if (type.contains("json")) {
            throw new IllegalStateException("语音合成服务没有返回音频：" + message(response.body(), type));
        }
        if (response.body() == null || response.body().length == 0) {
            throw new IllegalStateException("语音合成服务返回了空音频，检查一下参考音频路径是否正确");
        }
        return new Result(response.body(), plan.emotion());
    }

    /**
     * 流式合成：URL 参数和整段合成一样，只是 streaming_mode=2（流式 + 中等质量）。
     * 返回的流第一个块是 44 字节 WAV 头，之后是连续的 16-bit PCM；这里不缓冲整段音频。
     */
    public Stream streamSynthesize(String text, String emotion) throws Exception {
        VoiceConfigService.Voice voice = config.voice();
        Plan plan = plan(voice, text, emotion);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ttsUrl(voice, plan, "2")))
                .timeout(Duration.ofMinutes(3))
                .header("Accept", "audio/wav, application/json")
                .GET()
                .build();

        HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            String type = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            // 错误体一般很小，读一小段就够拼提示；读不到就当没有内容
            byte[] body = new byte[0];
            try (InputStream error = response.body()) {
                if (error != null) {
                    body = error.readNBytes(MAX_ERROR_BYTES);
                }
            }
            throw new IllegalStateException("语音合成服务返回 " + response.statusCode() + "："
                    + message(body, type));
        }
        if (response.body() == null) {
            throw new IllegalStateException("语音合成服务返回了空音频，检查一下参考音频路径是否正确");
        }
        return new Stream(response.body(), plan.emotion());
    }

    /**
     * 定这一次合成用什么参数：空文本 / 地址没填的报错、情绪选参考音频、超长截断。
     * 整段合成和流式合成共用，两边的报错文案和选素材的结果保持一致。
     */
    private Plan plan(VoiceConfigService.Voice voice, String text, String emotion) {
        String say = text == null ? "" : text.strip();
        if (say.isEmpty()) {
            throw new IllegalArgumentException("这句话是空的，没什么可读的");
        }
        if (voice.ttsUrl().isBlank()) {
            throw new IllegalArgumentException("还没填语音合成地址：请到「API 设置 → 语音」里填 GPT-SoVITS 的地址");
        }

        // 情绪切换开着就用情绪目录里的素材，关着或目录里没素材就退回页面上填的那条参考音频
        String refAudio = voice.refAudio();
        String promptText = voice.promptText();
        String usedEmotion = "";
        VoiceConfigService.EmotionParams tune = VoiceConfigService.EmotionParams.EMPTY;
        List<String> auxAudio = new ArrayList<>();
        if (voice.emotionOn() && !voice.emotionRoot().isBlank()) {
            Map<String, List<String>> material = emotionService.scan(voice.emotionRoot());
            String picked = pick(voice, say, emotion, material);
            if (!picked.isBlank()) {
                List<String> files = material.get(picked);
                // 这个情绪配了详细参数就用它：挑哪条 wav、参考文本、副参考音频、语速和采样参数
                VoiceConfigService.EmotionParams configured = voice.emotionParams().get(picked);
                if (configured != null) {
                    tune = configured;
                }
                String file = files.get(0);
                if (!tune.file().isBlank() && files.contains(tune.file())) {
                    file = tune.file();
                }
                refAudio = Path.of(voice.emotionRoot().trim(), picked, file).toString();
                // 副参考音频：只认这个情绪目录里还存在的 wav，按配置顺序拼成完整路径
                for (String aux : tune.auxFiles()) {
                    if (files.contains(aux)) {
                        auxAudio.add(Path.of(voice.emotionRoot().trim(), picked, aux).toString());
                    }
                }
                // 没有配套 txt：wav 文件名本身就是参考文本；情绪参数里填了参考文本就用填的
                promptText = !tune.promptText().isBlank()
                        ? tune.promptText()
                        : file.substring(0, file.length() - ".wav".length());
                usedEmotion = picked;
            }
        }

        if (refAudio.isBlank()) {
            throw new IllegalArgumentException("还没填参考音频：请到「API 设置 → 语音」里填 GPT-SoVITS 用的参考音频路径");
        }
        if (say.length() > MAX_TTS_CHARS) {
            say = shorten(say);
        }
        return new Plan(say, refAudio, promptText, usedEmotion, tune, auxAudio);
    }

    /** 拼 /tts 的地址；streamingMode 传 "false" 是整段，"2" 是流式（3 更快但音质更低） */
    private static String ttsUrl(VoiceConfigService.Voice voice, Plan plan, String streamingMode) {
        StringBuilder url = new StringBuilder(voice.ttsUrl())
                .append("/tts?text=").append(encode(plan.say()))
                .append("&text_lang=").append(encode(voice.textLang()))
                .append("&ref_audio_path=").append(encode(plan.refAudio()))
                .append("&prompt_lang=").append(encode(voice.promptLang()))
                .append("&text_split_method=cut5&batch_size=1&media_type=wav")
                .append("&streaming_mode=").append(streamingMode);
        if (!plan.promptText().isBlank()) {
            url.append("&prompt_text=").append(encode(plan.promptText()));
        }
        // 副参考音频：api_v2.py 的 aux_ref_audio_paths 是列表，GET 查询串用重复的同名参数传
        for (String aux : plan.auxAudio()) {
            url.append("&aux_ref_audio_paths=").append(encode(aux));
        }
        // 情绪自己的详细参数：填了哪项传哪项，没填的留给 GPT-SoVITS 的默认值
        VoiceConfigService.EmotionParams tune = plan.tune();
        if (tune != null) {
            if (tune.speedFactor() != null) {
                url.append("&speed_factor=").append(tune.speedFactor());
            }
            if (tune.topK() != null) {
                url.append("&top_k=").append(tune.topK());
            }
            if (tune.topP() != null) {
                url.append("&top_p=").append(tune.topP());
            }
            if (tune.temperature() != null) {
                url.append("&temperature=").append(tune.temperature());
            }
            if (tune.repetitionPenalty() != null) {
                url.append("&repetition_penalty=").append(tune.repetitionPenalty());
            }
            if (tune.fragmentInterval() != null) {
                url.append("&fragment_interval=").append(tune.fragmentInterval());
            }
            if (tune.seed() != null) {
                url.append("&seed=").append(tune.seed());
            }
        }
        return url.toString();
    }

    /**
     * 定这一次用哪个情绪：标签里给了且素材里有 → 用标签；否则本地规则；再否则配置的兜底情绪；
     * 最后实在不行就挑第一个有素材的情绪。都没有返回空串（退回单条参考音频）。
     */
    private String pick(VoiceConfigService.Voice voice, String text, String emotion,
                        Map<String, List<String>> material) {
        if (material.isEmpty()) {
            return "";
        }
        String tagged = emotion == null ? "" : emotion.trim();
        if (!tagged.isEmpty() && material.containsKey(tagged)) {
            return tagged;
        }
        String byRule = emotionService.ruleOf(text, material.keySet());
        if (byRule != null && material.containsKey(byRule)) {
            return byRule;
        }
        String preferred = voice.defaultEmotion();
        if (!preferred.isBlank() && material.containsKey(preferred)) {
            return preferred;
        }
        return material.keySet().iterator().next();
    }

    /** 把一段录音转成文字 */
    public Map<String, Object> transcribe(MultipartFile file) throws Exception {
        VoiceConfigService.Voice voice = config.voice();
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("录音是空的，再说一次试试");
        }
        if (file.getSize() > MAX_AUDIO_BYTES) {
            throw new IllegalArgumentException("录音太长了，一次说短一点");
        }
        if (voice.asrUrl().isBlank()) {
            throw new IllegalArgumentException("还没填语音识别地址：请先运行「启动语音识别.bat」，地址一般是 http://127.0.0.1:9881");
        }

        String name = file.getOriginalFilename() == null ? "voice.wav" : file.getOriginalFilename();
        String boundary = "----qingyue" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\n"
                + "Content-Type: " + mime(name) + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(file.getBytes());
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        String url = voice.asrUrl() + "/asr?language=" + encode(voice.asrLang());
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("语音识别服务返回 " + response.statusCode() + "："
                    + brief(response.body()));
        }

        String text;
        String language = "";
        int ms = 0;
        try {
            JsonNode root = mapper.readTree(response.body());
            text = root.path("text").asText("").strip();
            language = root.path("language").asText("");
            ms = root.path("ms").asInt(0);
        } catch (Exception e) {
            // 服务不是 JSON 也不要紧，宁可把原文当结果
            text = response.body() == null ? "" : response.body().strip();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("text", text);
        result.put("language", language);
        result.put("ms", ms);
        return result;
    }

    private static String mime(String name) {
        String ext = name.contains(".")
                ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
                : "wav";
        return switch (ext) {
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "webm" -> "audio/webm";
            case "ogg" -> "audio/ogg";
            default -> "audio/wav";
        };
    }

    /** 超长时在标点处截断，听起来不会断在半句话上 */
    private static String shorten(String text) {
        String head = text.substring(0, MAX_TTS_CHARS);
        int cut = Math.max(head.lastIndexOf('。'), Math.max(head.lastIndexOf('！'), head.lastIndexOf('？')));
        if (cut < MAX_TTS_CHARS / 2) {
            cut = Math.max(head.lastIndexOf('，'), Math.max(head.lastIndexOf(';'), head.lastIndexOf('；')));
        }
        return cut > 0 ? head.substring(0, cut + 1) : head;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /** 从错误响应里掏出一句人话：GPT-SoVITS 会把原因放在 message 里 */
    private String message(byte[] body, String type) {
        if (body == null || body.length == 0) {
            return "没有返回内容";
        }
        String text = new String(body, StandardCharsets.UTF_8);
        if (type.contains("json") || text.stripLeading().startsWith("{")) {
            try {
                JsonNode root = mapper.readTree(text);
                String message = root.path("message").asText("");
                if (!message.isBlank()) {
                    return message;
                }
            } catch (Exception ignored) {
                // 不是合法 JSON，按原文返回
            }
        }
        return brief(text);
    }

    private static String brief(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").trim();
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }
}
