package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.MusicBridgeService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/**
 * 音乐控制台的本地桥接控制（独立于 mpv 桥接）：
 * - GET  /ai/music/status  8092 通不通
 * - POST /ai/music/start   没通就用 python 拉起 voice/music_bridge.py
 *
 * 页面在点「文件夹 / foobar」之前会探一下，通不了就让后端帮忙启动，
 * 省掉手动开终端这一步；音乐桥接不会拉起 mpv。
 */
@RestController
@RequestMapping("/ai/music")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class MusicController {

    private final MusicBridgeService bridge;

    public MusicController(MusicBridgeService bridge) {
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
