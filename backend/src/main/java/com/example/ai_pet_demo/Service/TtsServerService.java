package com.example.ai_pet_demo.Service;

import com.example.ai_pet_demo.util.ModelErrors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * GPT-SoVITS 的权重与启动：
 * - models：扫安装目录里的 GPT_weights* / SoVITS_weights*，顺便读 tts_infer.yaml 里当前用的那一份
 * - switchModel：让 api_v2.py 现切权重（它自己会重新加载模型）
 * - startServer：9880 没通时用项目根目录的「启动语音合成.bat」把合成服务拉起来
 *
 * 安装目录由页面「API 设置 → 语音」里的「GPT-SoVITS 目录」决定，每次现取；
 * 目录不存在、yaml 读不了都只返回空，不抛异常，免得拖累整个语音页签。
 */
@Service
public class TtsServerService {

    private static final Logger log = LoggerFactory.getLogger(TtsServerService.class);

    /** 权重按后缀区分：GPT 模型是 .ckpt，SoVITS 模型是 .pth */
    private static final String GPT_SUFFIX = ".ckpt";
    private static final String SOVITS_SUFFIX = ".pth";
    /** 权重目录按前缀区分，后面可能还带版本后缀，例如 GPT_weights_v2ProPlus */
    private static final String GPT_DIR_PREFIX = "GPT_weights";
    private static final String SOVITS_DIR_PREFIX = "SoVITS_weights";
    /** 记录当前权重的配置文件（相对安装目录） */
    private static final String CONFIG_REL = "GPT_SoVITS/configs/tts_infer.yaml";
    /** 项目根目录里负责拉起合成服务的脚本 */
    private static final String BAT_NAME = "启动语音合成.bat";
    /** 探测端口是否已经在监听，等 2 秒就够 */
    private static final int PROBE_TIMEOUT_MS = 2000;

    private final HttpClient http;
    private final VoiceConfigService config;

    public TtsServerService(HttpClient http, VoiceConfigService config) {
        this.http = http;
        this.config = config;
    }

    // ==================== 对外接口 ====================

    /**
     * 安装目录里有哪些权重，以及当前正在用的是哪一份。
     * 返回 {root, gpt:[相对路径], sovits:[相对路径], current:{gpt, sovits, version}}，
     * 路径统一用正斜杠，和 set_gpt_weights 的 weights_path 参数一致。
     */
    public Map<String, Object> models(String root) {
        Path base = rootPath(root);
        List<String> gpt = scan(base, GPT_DIR_PREFIX, GPT_SUFFIX);
        List<String> sovits = scan(base, SOVITS_DIR_PREFIX, SOVITS_SUFFIX);
        String[] current = currentWeights(base);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("root", root == null ? "" : root.trim());
        result.put("gpt", gpt);
        result.put("sovits", sovits);

        Map<String, Object> now = new LinkedHashMap<>();
        now.put("gpt", current[0]);
        now.put("sovits", current[1]);
        now.put("version", current[2]);
        result.put("current", now);
        return result;
    }

    /**
     * 切换权重：先校验路径，再依次让 api_v2.py 换 GPT 和 SoVITS 的权重。
     * 参数是相对安装目录的路径，和页面上下拉里显示的一致。
     */
    public void switchModel(String root, String gptRel, String sovitsRel) {
        Path base = rootPath(root);
        if (base == null) {
            throw new IllegalArgumentException("还没填 GPT-SoVITS 目录：请到「API 设置 → 语音」里填安装目录");
        }
        if (!Files.isDirectory(base)) {
            throw new IllegalArgumentException("GPT-SoVITS 目录不存在：" + base);
        }
        String gpt = weight(base, gptRel, GPT_SUFFIX, "GPT 权重");
        String sovits = weight(base, sovitsRel, SOVITS_SUFFIX, "SoVITS 权重");
        if (config.voice().ttsUrl().isBlank()) {
            throw new IllegalArgumentException("还没填语音合成地址：请到「API 设置 → 语音」里填 GPT-SoVITS 的地址");
        }
        call("/set_gpt_weights?weights_path=" + encode(gpt), "GPT 权重");
        call("/set_sovits_weights?weights_path=" + encode(sovits), "SoVITS 权重");
    }

    /**
     * 一键启动合成服务：9880 已经通就直接返回，否则用「启动语音合成.bat」拉起一个新窗口，不等它加载完。
     */
    public Map<String, Object> startServer(String root) {
        String host = "127.0.0.1";
        int port = 9880;
        try {
            URI uri = URI.create(config.voice().ttsUrl());
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                host = uri.getHost();
            }
            if (uri.getPort() > 0) {
                port = uri.getPort();
            }
        } catch (Exception e) {
            log.debug("合成地址解析失败，按默认 127.0.0.1:9880 探测：{}", e.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        if (reachable(host, port)) {
            result.put("started", false);
            result.put("message", "合成服务已经在运行");
            return result;
        }

        Path bat = findBat();
        if (bat == null) {
            Path expected = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize().resolve(BAT_NAME);
            throw new IllegalArgumentException("没找到「" + BAT_NAME + "」，它应该放在项目根目录：" + expected);
        }
        try {
            // 用 start 打开一个独立窗口：合成服务要一直开着，不能跟着后端进程走
            new ProcessBuilder("cmd", "/c", "start", "", bat.toString())
                    .directory(bat.getParent().toFile())
                    .start();
        } catch (IOException e) {
            throw new IllegalStateException("拉起「" + BAT_NAME + "」失败：" + ModelErrors.reason(e));
        }
        log.info("已拉起 {}（配置的 GPT-SoVITS 目录：{}）", bat, root);
        result.put("started", true);
        result.put("message", "已开始启动，加载模型大约需要 20–60 秒");
        return result;
    }

    // ==================== 内部实现 ====================

    /** 安装目录；没填或不合法返回 null */
    private static Path rootPath(String root) {
        if (root == null || root.isBlank()) {
            return null;
        }
        try {
            return Path.of(root.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            log.debug("GPT-SoVITS 目录路径不合法（{}）：{}", root, e.getMessage());
            return null;
        }
    }

    /**
     * 扫某一类权重：目录名以 prefix 开头（含各种版本后缀）的文件夹里，
     * 后缀为 suffix 的文件都收进来，先按目录名、再按文件名排序，返回相对路径（正斜杠）。
     */
    private static List<String> scan(Path base, String prefix, String suffix) {
        List<String> result = new ArrayList<>();
        if (base == null || !Files.isDirectory(base)) {
            return result;
        }
        List<Path> folders = new ArrayList<>();
        try (var stream = Files.list(base)) {
            stream.filter(Files::isDirectory)
                    .filter(path -> path.getFileName().toString().startsWith(prefix))
                    .forEach(folders::add);
        } catch (Exception e) {
            log.debug("权重目录读取失败（{}）：{}", base, e.getMessage());
            return result;
        }
        folders.sort(Comparator.comparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)));
        for (Path folder : folders) {
            List<String> names = new ArrayList<>();
            try (var stream = Files.list(folder)) {
                stream.filter(Files::isRegularFile)
                        .map(path -> path.getFileName().toString())
                        .filter(name -> name.toLowerCase(Locale.ROOT).endsWith(suffix))
                        .forEach(names::add);
            } catch (Exception e) {
                log.debug("权重文件读取失败（{}）：{}", folder, e.getMessage());
                continue;
            }
            names.sort(String.CASE_INSENSITIVE_ORDER);
            for (String name : names) {
                String rel = base.relativize(folder.resolve(name)).toString().replace('\\', '/');
                result.add(rel);
            }
        }
        return result;
    }

    /**
     * 读 tts_infer.yaml 的 custom 段：t2s_weights_path（GPT）、vits_weights_path（SoVITS）、version。
     * 用逐行读的方式，只认 custom: 下面缩进的那几行，读不到就给空串。
     */
    private static String[] currentWeights(Path base) {
        String[] current = {"", "", ""};
        if (base == null) {
            return current;
        }
        Path file = base.resolve(CONFIG_REL);
        if (!Files.isRegularFile(file)) {
            return current;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("读取 {} 失败：{}", file, e.getMessage());
            return current;
        }
        boolean inCustom = false;
        for (String line : lines) {
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            // 顶格的键是一个新的版本段，只有 custom 段里的才算「当前权重」
            if (!Character.isWhitespace(line.charAt(0))) {
                inCustom = line.strip().equals("custom:");
                continue;
            }
            if (!inCustom) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 0) {
                continue;
            }
            String key = line.substring(0, colon).strip();
            String value = unquote(line.substring(colon + 1).strip()).replace('\\', '/');
            switch (key) {
                case "t2s_weights_path" -> current[0] = value;
                case "vits_weights_path" -> current[1] = value;
                case "version" -> current[2] = value;
                default -> {
                    // 其它键（device / is_half / bert 路径）跟页面无关
                }
            }
        }
        return current;
    }

    /** yaml 里的值可能带引号 */
    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    /** 校验一条权重路径：不能为空、不能带 ..、后缀要对、文件得真的在安装目录里 */
    private static String weight(Path base, String rel, String suffix, String label) {
        String value = rel == null ? "" : rel.trim().replace('\\', '/');
        if (value.isEmpty()) {
            throw new IllegalArgumentException("请先选好" + label + "文件");
        }
        if (value.contains("..")) {
            throw new IllegalArgumentException(label + "路径里不能有 ..");
        }
        if (!value.toLowerCase(Locale.ROOT).endsWith(suffix)) {
            throw new IllegalArgumentException(label + "必须是 " + suffix + " 文件：" + value);
        }
        Path target = base.resolve(value).normalize();
        if (!target.startsWith(base)) {
            throw new IllegalArgumentException(label + "不在 GPT-SoVITS 目录里：" + value);
        }
        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException(label + "文件不存在：" + target);
        }
        return value;
    }

    /** 调 api_v2.py 的换权重接口，把它的返回原文带出去 */
    private void call(String pathAndQuery, String label) {
        String url = config.voice().ttsUrl() + pathAndQuery;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("切换" + label + "被中断，请再试一次");
        } catch (Exception e) {
            throw new IllegalStateException("连接不上语音合成服务（" + config.voice().ttsUrl()
                    + "），先点「启动合成服务」：" + ModelErrors.reason(e));
        }
        String body = response.body() == null ? "" : response.body().strip();
        if (response.statusCode() != 200) {
            throw new IllegalStateException("切换" + label + "失败（" + response.statusCode() + "）：" + brief(body));
        }
        log.info("GPT-SoVITS {}已切换：{}", label, brief(body));
    }

    /** 9880 是否能连上：2 秒内连不上就当没起来 */
    private static boolean reachable(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), PROBE_TIMEOUT_MS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 项目根目录里的启动脚本：后端可能从 backend 目录启动，也可能从项目根启动，两处都找 */
    private static Path findBat() {
        Path cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (String candidate : new String[]{BAT_NAME, "../" + BAT_NAME}) {
            Path path = cwd.resolve(candidate).normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /** 服务的返回可能很长，截一下再带给页面 */
    private static String brief(String body) {
        if (body == null) {
            return "";
        }
        String text = body.replaceAll("\\s+", " ").trim();
        return text.length() <= 200 ? text : text.substring(0, 200) + "…";
    }
}
