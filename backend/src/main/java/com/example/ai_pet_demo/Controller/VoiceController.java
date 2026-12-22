package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.EmotionService;
import com.example.ai_pet_demo.Service.TtsServerService;
import com.example.ai_pet_demo.Service.VoiceConfigService;
import com.example.ai_pet_demo.Service.VoiceService;
import com.example.ai_pet_demo.util.ModelErrors;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 语音接口：
 * - GET  /ai/voice/config    读取合成 / 识别的地址、参考音频、语言、情绪切换
 * - PUT  /ai/voice/config    保存页面「API 设置 → 语音」里的配置
 * - GET  /ai/voice/emotions  列出情绪素材目录里每个情绪有哪些 wav
 * - GET  /ai/voice/models    列出 GPT-SoVITS 安装目录里的权重 + 当前用的那份
 * - POST /ai/voice/model     切换权重（body: {"gpt": "GPT_weights_x/a.ckpt", "sovits": "SoVITS_weights_x/a.pth"}）
 * - POST /ai/voice/start     9880 没通时拉起「启动语音合成.bat」
 * - POST /ai/voice/tts       合成一句（body: {"text": "...", "emotion": "开心"}），返回 audio/wav
 * - POST /ai/voice/tts/stream  流式合成同一句，边合成边把 WAV 头 + PCM 推给页面
 * - POST /ai/voice/asr       上传录音（字段 file），返回 {"text": "..."}
 */
@RestController
@RequestMapping("/ai/voice")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class VoiceController {

    private final VoiceConfigService config;
    private final VoiceService voice;
    private final EmotionService emotionService;
    private final TtsServerService ttsServer;

    public VoiceController(VoiceConfigService config, VoiceService voice, EmotionService emotionService,
                           TtsServerService ttsServer) {
        this.config = config;
        this.voice = voice;
        this.emotionService = emotionService;
        this.ttsServer = ttsServer;
    }

    @GetMapping("/config")
    public Map<String, Object> get() {
        return config.snapshot();
    }

    @PutMapping("/config")
    public Map<String, Object> save(@RequestBody Map<String, Object> body) {
        try {
            return config.update(body);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    /** 情绪素材清单：页面上用它提示「已发现几个情绪」并给默认情绪做候选 */
    @GetMapping("/emotions")
    public Map<String, Object> emotions() {
        VoiceConfigService.Voice current = config.voice();
        Map<String, List<String>> material = emotionService.scan(current.emotionRoot());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", current.emotionRoot());
        result.put("defaultEmotion", current.defaultEmotion());
        result.put("enabled", current.emotionOn());
        result.put("emotions", material);
        return result;
    }

    /** 权重清单：安装目录里的 GPT / SoVITS 权重 + tts_infer.yaml 里当前用的那份 */
    @GetMapping("/models")
    public Map<String, Object> models() {
        return ttsServer.models(config.voice().ttsRoot());
    }

    /** 切换权重：api_v2.py 收到后自己重新加载，页面等几秒再试听 */
    @PostMapping("/model")
    public Map<String, Object> switchModel(@RequestBody(required = false) Map<String, Object> body) {
        String gpt = text(body, "gpt");
        String sovits = text(body, "sovits");
        try {
            ttsServer.switchModel(config.voice().ttsRoot(), gpt, sovits);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("message", "已切换到 " + gpt + " / " + sovits);
            return result;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    /** 一键启动合成服务：已经在跑就直接返回，没跑就拉起「启动语音合成.bat」 */
    @PostMapping("/start")
    public Map<String, Object> start() {
        try {
            return ttsServer.startServer(config.voice().ttsRoot());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    @PostMapping("/tts")
    public ResponseEntity<byte[]> tts(@RequestBody(required = false) Map<String, Object> body) {
        String text = body == null || body.get("text") == null ? "" : String.valueOf(body.get("text"));
        String emotion = body == null || body.get("emotion") == null ? "" : String.valueOf(body.get("emotion"));
        try {
            VoiceService.Result result = voice.synthesize(text, emotion);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("audio/wav"))
                    .header("Cache-Control", "no-store")
                    // 这次实际用的情绪，方便排查；HTTP 头只能是 ASCII，中文先做 URL 编码
                    .header("X-Emotion", java.net.URLEncoder.encode(result.emotion(), java.nio.charset.StandardCharsets.UTF_8))
                    .body(result.audio());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "语音合成失败：" + ModelErrors.reason(e));
        }
    }

    /**
     * 流式合成：上游边合成边往回推，这里原样转给页面，让第一句更快出声。
     * 不用缓冲整段音频，页面拿到 WAV 头后面的 PCM 就能先播起来。
     */
    @PostMapping("/tts/stream")
    public ResponseEntity<StreamingResponseBody> ttsStream(@RequestBody(required = false) Map<String, Object> body) {
        String text = text(body, "text");
        String emotion = text(body, "emotion");
        VoiceService.Stream stream;
        try {
            stream = voice.streamSynthesize(text, emotion);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "语音合成失败：" + ModelErrors.reason(e));
        }
        StreamingResponseBody output = out -> {
            // 页面点了停止或换了下一句会直接断开连接，这时安静收场就行
            try (InputStream audio = stream.audio()) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = audio.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
            } catch (IOException ignored) {
                // 客户端已经走了，把这次的上游连接丢掉即可
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("audio/wav"))
                .header("Cache-Control", "no-store")
                // HTTP 头只能是 ASCII，中文情绪先做 URL 编码
                .header("X-Emotion", URLEncoder.encode(stream.emotion(), StandardCharsets.UTF_8))
                .body(output);
    }

    @PostMapping("/asr")
    public Map<String, Object> asr(@RequestParam("file") MultipartFile file) {
        try {
            return voice.transcribe(file);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "语音识别失败：" + ModelErrors.reason(e));
        }
    }

    /** 从请求体里取一个字符串，缺了当空串 */
    private static String text(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return "";
        }
        return String.valueOf(body.get(key));
    }
}
