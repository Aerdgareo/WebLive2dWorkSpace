package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.VisionService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 图片识别接口：
 * POST /ai/images  上传一张图片（multipart，字段名 file），返回识别出的文字描述。
 *
 * 前端把描述拼进这一轮提问，主对话模型不用自己看图片。
 */
@RestController
@RequestMapping("/ai/images")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class ImageController {

    private final VisionService vision;
    private final com.example.ai_pet_demo.Service.MpvBridgeService bridge;

    public ImageController(VisionService vision,
                           com.example.ai_pet_demo.Service.MpvBridgeService bridge) {
        this.vision = vision;
        this.bridge = bridge;
    }

    @PostMapping
    public Map<String, Object> upload(@RequestParam("file") MultipartFile file) {
        try {
            return vision.describe(file);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            String reason = VisionService.reason(e);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "图片识别失败：" + reason);
        }
    }

    /**
     * 截屏问答：让本机桥接截一张屏，再交给视觉模型。
     * mode=browser 是当前这一屏（看板娘所在的浏览器就在画面里）；
     * mode=desktop 会先把标题匹配到的浏览器最小化再截，等于「排除当前浏览器」。
     */
    @PostMapping("/screen")
    public Map<String, Object> screen(
            @RequestParam(name = "mode", defaultValue = "browser") String mode,
            @RequestParam(name = "title", defaultValue = "") String title) {
        byte[] data;
        try {
            data = bridge.capture(mode, title);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "截屏失败：" + e.getMessage());
        }
        try {
            Map<String, Object> result = new LinkedHashMap<>(vision.describeImage(data, "screen.jpg"));
            result.put("mode", mode);
            result.put("bytes", data.length);
            return result;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "截图识别失败：" + VisionService.reason(e));
        }
    }

    /**
     * 截屏但不识别：只把整屏截图交回前端，由页面上的选区浮层让用户自由框选。
     * 返回 { mode, bytes, image: "data:image/jpeg;base64,..." }。
     */
    @PostMapping("/grab")
    public Map<String, Object> grab(
            @RequestParam(name = "mode", defaultValue = "browser") String mode,
            @RequestParam(name = "title", defaultValue = "") String title) {
        byte[] data;
        try {
            data = bridge.capture(mode, title);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "截屏失败：" + e.getMessage());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", mode);
        result.put("bytes", data.length);
        result.put("image", "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(data));
        return result;
    }

    /** 图片功能是否配置好，页面可以提前提示（主模型识图 / 视觉模型识图两种模式都算就绪） */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        boolean main = "main".equals(vision.visionMode());
        result.put("ready", vision.ready());
        result.put("mode", vision.visionMode());
        result.put("model", main ? vision.chatModelName() : vision.modelName());
        return result;
    }
}
