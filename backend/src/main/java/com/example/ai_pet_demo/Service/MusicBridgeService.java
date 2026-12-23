package com.example.ai_pet_demo.Service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 音乐控制台用的音乐桥接（voice/music_bridge.py，端口 8092）。
 * 和 mpv 桥接（8091）分开：音乐只列目录、发音频文件、转发 foobar2000 指令，
 * 拉起它不会带起 mpv，也不依赖 mpv 是否在运行。
 *
 * 页面点「文件夹 / foobar」时如果发现 8092 没在听，就由后端把脚本拉起来，
 * 不用再让用户自己去开一个终端。
 */
@Service
public class MusicBridgeService {

    private static final Logger log = LoggerFactory.getLogger(MusicBridgeService.class);

    public static final int PORT = 8092;
    private static final String SCRIPT_NAME = "music_bridge.py";
    /** 起来之后等端口的时间：每轮 500ms，最多 12 轮（6 秒） */
    private static final int WAIT_ROUNDS = 12;
    private static final int WAIT_STEP_MS = 500;

    /** 8092 有没有在监听 */
    public boolean reachable() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), 400);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 当前状态：{running, port} */
    public Map<String, Object> status() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("running", reachable());
        result.put("port", PORT);
        return result;
    }

    /**
     * 没在跑就拉起来。返回 {started, running, message}：
     * started 表示这次是不是真的去启动了，running 是最终端口通不通。
     */
    public Map<String, Object> start() {
        Map<String, Object> result = new LinkedHashMap<>();
        if (reachable()) {
            result.put("started", false);
            result.put("running", true);
            result.put("message", "音乐桥接已经在运行");
            return result;
        }

        Path script = findScript();
        if (script == null) {
            throw new IllegalStateException("没找到 voice/" + SCRIPT_NAME
                    + "，它应该在项目根目录的 voice 文件夹里");
        }

        boolean launched = false;
        for (String python : List.of("pythonw", "pyw", "python", "py")) {
            if (spawn(python, script)) {
                launched = true;
                if (waitForPort()) {
                    log.info("已用 {} 拉起音乐桥接：{}", python, script);
                    result.put("started", true);
                    result.put("running", true);
                    result.put("message", "音乐桥接已启动");
                    return result;
                }
            }
        }

        result.put("started", launched);
        result.put("running", reachable());
        result.put("message", launched
                ? "启动命令发出去了，但 8092 还没通，稍等一下再点一次"
                : "没能启动 python，请确认命令行里能直接运行 python");
        return result;
    }

    /** 起后台 python 进程跑脚本：优先 pythonw / pyw（GUI 版解释器，没有控制台窗口），
     *  没有才退回 python / py；直接起子进程、输出丢弃，不再经 `cmd /c start`，否则每次拉起都会弹一个命令行窗口 */
    private boolean spawn(String python, Path script) {
        try {
            new ProcessBuilder(python, script.toString())
                    .directory(script.getParent().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return true;
        } catch (IOException e) {
            log.debug("用 {} 启动音乐桥接失败：{}", python, e.getMessage());
            return false;
        }
    }

    /** 等端口起来 */
    private boolean waitForPort() {
        for (int i = 0; i < WAIT_ROUNDS; i++) {
            if (reachable()) {
                return true;
            }
            try {
                Thread.sleep(WAIT_STEP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** 从工作目录往上找 voice/music_bridge.py（后端可能从 backend/、项目根或上层目录启动） */
    private Path findScript() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 5 && dir != null; i++) {
            for (String prefix : List.of("voice", "qingyue-pet/voice", "qingyue-pet\\voice")) {
                Path candidate = dir.resolve(prefix).resolve(SCRIPT_NAME);
                if (Files.isRegularFile(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        return null;
    }
}
