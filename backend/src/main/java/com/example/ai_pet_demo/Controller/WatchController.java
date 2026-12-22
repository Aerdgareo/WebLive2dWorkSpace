package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.MpvBridgeService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 「一起看视频」的本地桥接控制：
 * - GET  /ai/watch/status  8091 通不通
 * - POST /ai/watch/start   没通就用 python 拉起 voice/mpv_bridge.py
 *
 * 页面在点「mpv / 浏览 / 字幕」之前会探一下，通不了就让后端帮忙启动，
 * 省掉手动开终端这一步。
 */
@RestController
@RequestMapping("/ai/watch")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class WatchController {

    private final MpvBridgeService bridge;

    public WatchController(MpvBridgeService bridge) {
        this.bridge = bridge;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return bridge.status();
    }

    @PostMapping("/start")
    public Map<String, Object> start() {
        try {
            return bridge.start();
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }
}
