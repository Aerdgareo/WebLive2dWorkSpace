package com.example.ai_pet_demo.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 语音配置：合成走本地 GPT-SoVITS，识别走本地 WhisperX 服务。
 *
 * 三层取值，从高到低：
 * 1. 页面上保存的值（存在用户目录的 .qingyue/voice-config.json，重启后还在）
 * 2. application.properties 里的 ai.voice.*
 * 3. 代码里的兜底默认值
 */
@Service
public class VoiceConfigService {

    /**
     * 一份语音配置：两个服务地址 + GPT-SoVITS 安装目录 + 参考音频 + 语言 + 情绪切换。
     *
     * 情绪相关三项说明：
     * - emotionEnabled：三态字符串，空串表示跟随默认，页面上显式设置时为 "true" / "false"
     * - emotionRoot：情绪素材根目录（每个情绪一个子文件夹，里面放 wav）
     * - defaultEmotion：兜底情绪，规则也判不出来时用它
     *
     * ttsRoot 是 GPT-SoVITS 的安装目录，页面上的「切换模型 / 启动合成服务」都按它找权重和启动脚本。
     *
     * streamMode 也是三态字符串：空串跟随默认（默认流式），"true" 流式播放，"false" 整段播放。
     */
    public record Voice(String ttsUrl, String asrUrl, String ttsRoot, String refAudio, String promptText,
                        String promptLang, String textLang, String asrLang,
                        String emotionEnabled, String emotionRoot, String defaultEmotion,
                        String streamMode) {

        /** 情绪自动切换是否生效：空串按「开」处理，和页面上的默认一致 */
        public boolean emotionOn() {
            String value = emotionEnabled == null ? "" : emotionEnabled.trim().toLowerCase();
            if (value.isEmpty()) {
                return true;
            }
            return !("false".equals(value) || "0".equals(value) || "off".equals(value) || "no".equals(value));
        }

        /** 是否用流式合成：空串按「开」处理，和页面上的默认一致 */
        public boolean streamOn() {
            String value = streamMode == null ? "" : streamMode.trim().toLowerCase();
            if (value.isEmpty()) {
                return true;
            }
            return !("false".equals(value) || "0".equals(value) || "off".equals(value) || "no".equals(value));
        }

        /** 兜底情绪；没配置时用「温柔」 */
        public String defaultEmotion() {
            String value = defaultEmotion == null ? "" : defaultEmotion.trim();
            return value.isEmpty() ? "温柔" : value;
        }

        /** 给页面看的形态：布尔用 true/false，方便直接绑下拉框 */
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ttsUrl", ttsUrl);
            map.put("asrUrl", asrUrl);
            map.put("ttsRoot", ttsRoot);
            map.put("refAudio", refAudio);
            map.put("promptText", promptText);
            map.put("promptLang", promptLang);
            map.put("textLang", textLang);
            map.put("asrLang", asrLang);
            map.put("emotionEnabled", emotionOn());
            map.put("emotionRoot", emotionRoot);
            map.put("defaultEmotion", defaultEmotion());
            map.put("streamMode", streamOn());
            return map;
        }

        /** 落盘用的形态：三态字段保留原样，空串才代表「跟随默认」 */
        private Map<String, Object> storeMap() {
            Map<String, Object> map = toMap();
            map.put("emotionEnabled", emotionEnabled == null ? "" : emotionEnabled);
            map.put("emotionRoot", emotionRoot == null ? "" : emotionRoot);
            map.put("defaultEmotion", defaultEmotion == null ? "" : defaultEmotion);
            map.put("streamMode", streamMode == null ? "" : streamMode);
            return map;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(VoiceConfigService.class);
    private static final int MAX_URL = 300;
    private static final int MAX_REF_AUDIO = 600;
    private static final int MAX_PROMPT = 300;
    private static final int MAX_EMOTION_ROOT = 600;
    private static final int MAX_EMOTION_NAME = 30;
    private static final int MAX_TTS_ROOT = 300;

    /** GPT-SoVITS v2 以上支持的语言代码 */
    private static final Set<String> TTS_LANGS = Set.of(
            "all_zh", "zh", "en", "all_ja", "ja", "all_yue", "yue", "all_ko", "ko", "auto", "auto_yue");
    /** WhisperX（faster-whisper）用的语言代码，auto 表示自动判断 */
    private static final Set<String> ASR_LANGS = Set.of("auto", "zh", "en", "ja", "yue", "ko");

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Path storeFile;
    /** application.properties 里的原始值，页面「恢复默认」和兜底都用它 */
    private final Voice defaults;
    /** 页面上保存过的值；空串表示这一项跟随默认 */
    private volatile Voice saved = new Voice("", "", "", "", "", "", "", "", "", "", "", "");

    public VoiceConfigService(@Value("${ai.voice.tts-url:http://127.0.0.1:9880}") String ttsUrl,
                              @Value("${ai.voice.asr-url:http://127.0.0.1:9881}") String asrUrl,
                              @Value("${ai.voice.tts-root:E:/GPT-SoVITS-v5-20261006}") String ttsRoot,
                              @Value("${ai.voice.ref-audio:}") String refAudio,
                              @Value("${ai.voice.prompt-text:}") String promptText,
                              @Value("${ai.voice.prompt-lang:zh}") String promptLang,
                              @Value("${ai.voice.text-lang:zh}") String textLang,
                              @Value("${ai.voice.asr-lang:zh}") String asrLang,
                              @Value("${ai.voice.emotion-enabled:true}") String emotionEnabled,
                              @Value("${ai.voice.emotion-root:}") String emotionRoot,
                              @Value("${ai.voice.default-emotion:温柔}") String defaultEmotion,
                              @Value("${ai.voice.stream-mode:true}") String streamMode,
                              @Value("${ai.voice.file:}") String storeFileConfig) {
        this.defaults = new Voice(clean(ttsUrl), clean(asrUrl), trim(ttsRoot), trim(refAudio), trim(promptText),
                lang(promptLang, "zh", TTS_LANGS), lang(textLang, "zh", TTS_LANGS),
                lang(asrLang, "zh", ASR_LANGS), toggle(emotionEnabled), trim(emotionRoot),
                trim(defaultEmotion), toggle(streamMode));
        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "voice-config.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    /** 当前生效的语音配置 */
    public Voice voice() {
        Voice s = saved;
        return new Voice(
                firstNonBlank(s.ttsUrl(), defaults.ttsUrl()),
                firstNonBlank(s.asrUrl(), defaults.asrUrl()),
                firstNonBlank(s.ttsRoot(), defaults.ttsRoot()),
                firstNonBlank(s.refAudio(), defaults.refAudio()),
                firstNonBlank(s.promptText(), defaults.promptText()),
                firstNonBlank(s.promptLang(), defaults.promptLang()),
                firstNonBlank(s.textLang(), defaults.textLang()),
                firstNonBlank(s.asrLang(), defaults.asrLang()),
                firstNonBlank(s.emotionEnabled(), defaults.emotionEnabled()),
                firstNonBlank(s.emotionRoot(), defaults.emotionRoot()),
                firstNonBlank(s.defaultEmotion(), defaults.defaultEmotion()),
                firstNonBlank(s.streamMode(), defaults.streamMode()));
    }

    /** 给页面看的当前配置 + 默认值 */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("voice", voice().toMap());
        result.put("defaults", Map.of("voice", defaults.toMap()));
        result.put("file", storeFile.toString());
        return result;
    }

    /** 保存页面提交的配置；字段留空表示恢复该字段的默认值 */
    public synchronized Map<String, Object> update(Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new IllegalArgumentException("配置内容不能为空");
        }
        Object raw = body.get("voice");
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("缺少语音配置");
        }
        Voice voice = new Voice(
                clean(text(map.get("ttsUrl"))),
                clean(text(map.get("asrUrl"))),
                trim(text(map.get("ttsRoot"))),
                trim(text(map.get("refAudio"))),
                trim(text(map.get("promptText"))),
                lang(text(map.get("promptLang")), defaults.promptLang(), TTS_LANGS),
                lang(text(map.get("textLang")), defaults.textLang(), TTS_LANGS),
                lang(text(map.get("asrLang")), defaults.asrLang(), ASR_LANGS),
                toggle(map.get("emotionEnabled")),
                trim(text(map.get("emotionRoot"))),
                trim(text(map.get("defaultEmotion"))),
                toggle(map.get("streamMode")));
        validate(voice);
        this.saved = voice;
        save();
        return snapshot();
    }

    // ==================== 内部实现 ====================

    private static void validate(Voice voice) {
        checkUrl(voice.ttsUrl(), "合成地址");
        checkUrl(voice.asrUrl(), "识别地址");
        if (voice.ttsRoot().length() > MAX_TTS_ROOT) {
            throw new IllegalArgumentException("GPT-SoVITS 目录太长");
        }
        if (voice.refAudio().length() > MAX_REF_AUDIO) {
            throw new IllegalArgumentException("参考音频路径太长");
        }
        if (voice.promptText().length() > MAX_PROMPT) {
            throw new IllegalArgumentException("参考音频文本太长");
        }
        if (voice.emotionRoot().length() > MAX_EMOTION_ROOT) {
            throw new IllegalArgumentException("情绪素材目录太长");
        }
        if (voice.defaultEmotion().length() > MAX_EMOTION_NAME) {
            throw new IllegalArgumentException("默认情绪太长");
        }
    }

    private static void checkUrl(String url, String label) {
        if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException(label + "要以 http:// 或 https:// 开头");
        }
        if (url.length() > MAX_URL) {
            throw new IllegalArgumentException(label + "太长");
        }
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            JsonNode node = mapper.readTree(Files.readString(storeFile)).path("voice");
            if (!node.isObject()) {
                return;
            }
            this.saved = new Voice(
                    clean(node.path("ttsUrl").asText("")),
                    clean(node.path("asrUrl").asText("")),
                    trim(node.path("ttsRoot").asText("")),
                    trim(node.path("refAudio").asText("")),
                    trim(node.path("promptText").asText("")),
                    trim(node.path("promptLang").asText("")),
                    trim(node.path("textLang").asText("")),
                    trim(node.path("asrLang").asText("")),
                    toggle(node.path("emotionEnabled")),
                    trim(node.path("emotionRoot").asText("")),
                    trim(node.path("defaultEmotion").asText("")),
                    toggle(node.path("streamMode")));
        } catch (Exception e) {
            log.warn("语音配置读取失败，改用默认值：{}", e.getMessage());
        }
    }

    private void save() {
        Map<String, Object> data = new LinkedHashMap<>();
        // 落盘用带三态的形态，页面上「跟随默认」的空串才不会在重启后变成显式值
        data.put("voice", saved.storeMap());
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(data));
        } catch (Exception e) {
            throw new IllegalStateException("语音配置保存失败：" + e.getMessage());
        }
    }

    private static String lang(String value, String fallback, Set<String> allowed) {
        String text = trim(value).toLowerCase();
        return allowed.contains(text) ? text : fallback;
    }

    /** 三态开关：只认 true / false，其余（含空串）都表示跟随默认 */
    private static String toggle(Object value) {
        if (value instanceof Boolean flag) {
            return flag ? "true" : "false";
        }
        String text = value instanceof JsonNode node ? node.asText("") : text(value);
        text = trim(text).toLowerCase();
        if ("true".equals(text)) {
            return "true";
        }
        return "false".equals(text) ? "false" : "";
    }

    /** 去掉首尾空白和末尾斜杠，避免拼出 http://x//tts */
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
