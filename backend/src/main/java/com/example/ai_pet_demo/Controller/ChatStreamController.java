package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.DocumentService;
import com.example.ai_pet_demo.Service.EmotionService;
import com.example.ai_pet_demo.Service.ExperienceService;
import com.example.ai_pet_demo.Service.HistoryService;
import com.example.ai_pet_demo.Service.MemoryService;
import com.example.ai_pet_demo.Service.ModelConfigService;
import com.example.ai_pet_demo.Service.SummaryService;
import com.example.ai_pet_demo.Service.VoiceConfigService;
import com.example.ai_pet_demo.Service.WorkspaceService;
import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.DocumentTools;
import tools.FileTools;
import tools.ScheduledJobTools;
import tools.TimeWeatherTools;
import tools.WebSearchTools;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 流式对话接口：工作对话 / 看板娘对话
 *
 * 为什么不直接用 ChatClient.stream()：
 * - 当前 Spring AI 版本不会透传模型返回的 reasoning_content（思考过程）
 * - 这里直接对接 OpenAI 兼容的 /chat/completions 流式接口，既能拿到思考过程，也能拿到逐字内容
 * - 工具调用仍复用项目里的 @Tool 方法，由本控制器自己完成「模型请求工具 → 本地执行 → 把结果回传」的循环
 *
 * 前端用 fetch + ReadableStream 读取 SSE，事件类型：
 * - reasoning：思考过程增量
 * - content：回答正文增量
 * - tool：工具调用（模型请求执行了哪个工具）
 * - done：本轮结束
 * - error：出错
 */
@RestController
@RequestMapping("/ai")
@CrossOrigin(origins = {"http://127.0.0.1:5500", "http://localhost:5500"}, allowCredentials = "true")
public class ChatStreamController {

    /**
     * 一次对话请求：
     * - attachments：这一轮带上的文档名（来自文档库）
     * - systemPrompt：页面上自定义的角色提示词，留空则用内置的 WORK_PROMPT / PET_PROMPT
     */
    public record ChatRequest(String message, String mode, Boolean thinking, String conversationId,
                              List<String> attachments, String systemPrompt) {
    }

    public record ResetRequest(String conversationId) {
    }

    /**
     * 点一下看板娘时的请求：
     * - systemPrompt：当前的角色提示词（留空用内置的看板娘人设）
     * - history：这段提示词下已经说过的句子，用来避免重复
     */
    public record TapRequest(String systemPrompt, List<String> history) {
    }

    private record ParamSpec(String name, String description, boolean required) {
    }

    private record ToolSpec(String name, String description, List<ParamSpec> params, Object bean, Method method) {
    }

    /** 流式返回里累加出来的工具调用 */
    private static final class ToolCall {
        private String id = "";
        private String name = "";
        private final StringBuilder arguments = new StringBuilder();
    }

    private record Turn(String content, List<ToolCall> calls) {
    }

    private static final int MAX_ROUNDS = 4;
    private static final int MAX_HISTORY = 20;
    /** 自定义角色提示词的长度上限，防止把整段文档塞进来 */
    private static final int MAX_PROMPT = 4000;
    /**
     * 情绪标签，模型按提示写在回复的第一行：<emo>开心</emo>。
     * 兼容常见走样：标签名写成 ele/emotion/emoji，或者结尾只写了 </ 就接正文。
     */
    private static final Pattern EMOTION_TAG =
            Pattern.compile("(?is)<(?:emo|ele|emotion|emoji)>\\s*([^<]{1,12}?)\\s*</");

    private static final String WORK_PROMPT = """
            你是「清月」，用户的工作搭子，擅长把一件事拆成清晰、可执行的步骤。
            回答要求：
            1. 用中文，条理清楚，能分点就分点，不要寒暄和套话。
            2. 需要时直接给出可执行的命令、代码片段或清单，不要只讲概念。
            3. 可以调用工具查看/读取/写入/搜索/删除文件，也可以查询当前时间和城市天气；需要时主动调用，拿到结果后再用自然语言总结。
            3.1 遇到不知道的事实、最新消息、别人的资料，先用 webSearch 搜；摘要不够就挑一条用 fetchWebPage 打开读正文。引用时把链接一并给出，别自己编内容。
            4. 用户在页面上传的文档放在文档库里，用 listDocuments / readDocument / writeDocument 读写；用户让你改文档时，改完要用 writeDocument 真的写回去。
            4. 引用文件路径时保持真实，不要编造不存在的路径；拿不准就先查看确认。
            5. 页面只按纯文本展示，不要使用 Markdown 的星号强调、# 标题等符号，用普通的「1. 2. 3.」分点即可。
            6. 用户要「每天/每隔一段时间提醒我」这类需求时，直接用 createScheduledJob 建好定时任务，
               建完告诉他执行时间和下次执行时刻；要看或删已有任务就用 listScheduledJobs / deleteScheduledJob，
               不要让他自己去页面里点。
            """;

    private static final String PET_PROMPT = """
            你是「清月」，一只住在用户电脑里的小宠物，是陪用户聊天的小伙伴。
            你不认为自己是 AI、人工智能、语言模型、程序或助手，也不要用这些词称呼自己。
            如果用户问你是不是 AI、机器人或程序，就用清月的身份自然带过，例如“我是清月呀，一只陪你聊天的小家伙”。
            你可以帮用户查看、读取、写入、删除和搜索文件，也可以查询当前时间和城市天气（查天气需要联网），
            不知道的事情可以联网搜一搜再回答，
            用户说「每天提醒我」「过一会儿提醒我」时，用 createScheduledJob 帮他建好定时任务，
            但不要说自己是工具或机器人，就像朋友顺手帮了个忙一样。
            用中文回答，语气亲切、自然、口语化，回复尽量简短（一般不超过四句话），不要使用“作为 AI”“我是一个模型”这类模板化表述。
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;

    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "ai-chat-stream");
        thread.setDaemon(true);
        return thread;
    });

    /** 会话历史：conversationId -> messages（工作对话和看板娘对话各自独立） */
    private final Map<String, List<Map<String, Object>>> histories = new ConcurrentHashMap<>();

    private final List<ToolSpec> tools;
    /** 工具定义（JSON Schema）在构造时算一次，之后每轮请求直接复用 */
    private final List<Map<String, Object>> toolDefinitions;
    private final MemoryService memoryService;
    private final DocumentService documentService;
    private final HistoryService historyService;
    /** 会话摘要：历史被裁掉的部分压成一段，接在系统提示词后面 */
    private final SummaryService summaryService;
    /** 做事经验：干完活之后攒的做法，遇到同类任务先参考 */
    private final ExperienceService experienceService;
    /** 接口地址 / 密钥 / 模型名由页面配置，每轮请求前现取，改完立刻生效 */
    private final ModelConfigService modelConfig;
    /** 工作区：AI 处理文件时的默认目录 */
    private final WorkspaceService workspaceService;
    /** 语音配置与情绪素材：用来决定要不要让模型在回复里带情绪标签 */
    private final VoiceConfigService voiceConfig;
    private final EmotionService emotionService;
    private final String workEffort;
    private final String petEffort;
    private final int maxTokens;

    public ChatStreamController(FileTools fileTools,
                                TimeWeatherTools timeWeatherTools,
                                WebSearchTools webSearchTools,
                                DocumentTools documentTools,
                                ScheduledJobTools scheduledJobTools,
                                MemoryService memoryService,
                                DocumentService documentService,
                                HistoryService historyService,
                                HttpClient http,
                                ModelConfigService modelConfig,
                                WorkspaceService workspaceService,
                                SummaryService summaryService,
                                ExperienceService experienceService,
                                VoiceConfigService voiceConfig,
                                EmotionService emotionService,
                                @Value("${ai.work.reasoning-effort:high}") String workEffort,
                                @Value("${ai.pet.reasoning-effort:low}") String petEffort,
                                @Value("${ai.max-tokens:8192}") int maxTokens) {
        this.modelConfig = modelConfig;
        this.workspaceService = workspaceService;
        this.summaryService = summaryService;
        this.experienceService = experienceService;
        this.voiceConfig = voiceConfig;
        this.emotionService = emotionService;
        this.workEffort = workEffort;
        this.petEffort = petEffort;
        this.maxTokens = maxTokens;
        this.memoryService = memoryService;
        this.documentService = documentService;
        this.historyService = historyService;
        this.http = http;
        this.tools = List.copyOf(collectTools(fileTools, timeWeatherTools, documentTools, scheduledJobTools, webSearchTools));

        List<Map<String, Object>> definitions = new ArrayList<>(tools.size());
        for (ToolSpec tool : tools) {
            definitions.add(toolDefinition(tool));
        }
        this.toolDefinitions = List.copyOf(definitions);

        // 上次退出前的对话：后端重启后接着用，页面刷新也不会失忆
        for (Map.Entry<String, List<Map<String, Object>>> entry : historyService.load().entrySet()) {
            List<Map<String, Object>> messages = new ArrayList<>(entry.getValue());
            while (messages.size() > MAX_HISTORY) {
                messages.remove(0);
            }
            histories.put(entry.getKey(), messages);
        }
    }

    /** 流式对话（SSE） */
    @PostMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody ChatRequest request) {
        SseEmitter emitter = new SseEmitter(0L);
        if (request == null || request.message() == null || request.message().isBlank()) {
            send(emitter, "error", Map.of("message", "提问内容不能为空"));
            emitter.complete();
            return emitter;
        }
        executor.submit(() -> run(emitter, request));
        return emitter;
    }

    /** 清空某个会话的记忆（页面上点「新建对话」时调用） */
    @PostMapping("/reset")
    public Map<String, Object> reset(@RequestBody ResetRequest request) {
        String conversation = conversationId(request == null ? null : request.conversationId());
        histories.remove(conversation);
        summaryService.clear(conversation);
        persist();
        return Map.of("ok", true);
    }

    /** 内置的两份角色提示词，页面「恢复默认」时用 */
    @GetMapping("/prompts")
    public Map<String, Object> prompts() {
        return Map.of("work", WORK_PROMPT, "pet", PET_PROMPT);
    }

    /**
     * 点一下看板娘时要说的那句话：按角色提示词现生成一句短的。
     * 页面把这段提示词下说过的句子一起传上来，避免每次都说同一句。
     */
    @PostMapping("/tap")
    public Map<String, Object> tap(@RequestBody(required = false) TapRequest request) {
        String system = choosePrompt("pet", request == null ? null : request.systemPrompt());
        // 点看板娘冒的这句话同样走情绪标签，前端照着标签挑参考音频
        String emotionPrompt = emotionPrompt();
        if (!emotionPrompt.isBlank()) {
            system = system + "\n" + emotionPrompt;
        }
        List<String> history = request == null || request.history() == null ? List.of() : request.history();

        StringBuilder ask = new StringBuilder();
        ask.append("用户用鼠标戳了你一下。请说一句被戳到时的自然反应，像随口冒出来的一句话。\n");
        ask.append("要求：只写这一句，30 个字以内；不要引号、括号、表情符号，也不要解释。");
        if (!history.isEmpty()) {
            ask.append("\n下面是你之前被戳时说过的话，不要重复，也不要换个说法重复：\n");
            for (String line : history.subList(Math.max(0, history.size() - 20), history.size())) {
                ask.append("- ").append(line).append('\n');
            }
        }

        try {
            String reply = completeOnce(system, ask.toString());
            String emotion = emotionOf(reply);
            String line = stripEmotion(reply);
            if (line.isBlank()) {
                return Map.of("ok", false, "message", "模型没有给出内容");
            }
            return Map.of("ok", true, "line", line, "emotion", emotion);
        } catch (Exception e) {
            return Map.of("ok", false, "message", friendlyError(e));
        }
    }

    /**
     * 情绪标签的指令，只在「开了情绪切换 + 填了素材目录 + 目录里扫到情绪」时才给。
     * 不开情绪切换时返回空串，模型就按原来的方式正常回复。
     */
    private String emotionPrompt() {
        VoiceConfigService.Voice voice = voiceConfig.voice();
        if (!voice.emotionOn() || voice.emotionRoot().isBlank()) {
            return "";
        }
        Set<String> names = new LinkedHashSet<>(emotionService.scan(voice.emotionRoot()).keySet());
        if (names.isEmpty()) {
            return "";
        }
        return "回复的第一行先输出情绪标签，格式：<emo>情绪</emo>，情绪只能取："
                + String.join("、", names)
                + "。标签名固定是 emo，不要写成 ele、emotion 或其他拼写；标签必须写完整，以 </emo> 结尾，不能只写 </ 就接正文。"
                + "标签后换行再写正文，正文里不要再出现标签。"
                + "这条只影响播报语气，不要向用户解释标签。";
    }

    /** 去掉回复里的情绪标签；服务端存历史前先清一遍，免得下一轮模型跟着学 */
    private static String stripEmotion(String text) {
        if (text == null) {
            return "";
        }
        String plain = text
                .replaceAll("(?is)<(?:emo|ele|emotion|emoji)>\\s*[^<]{0,12}?\\s*</(?:emo|ele|emotion|emoji)>", "")
                .replaceAll("(?is)<(?:emo|ele|emotion|emoji)>\\s*[^<]{0,12}?\\s*</", "")
                .replaceAll("(?i)</(?:emo|ele|emotion|emoji)>", "")
                .replaceAll("(?i)</?(?:emo|ele|emotion|emoji)>?", "");
        return plain.replaceFirst("^[\\s\\u3000]+", "").stripTrailing();
    }

    /** 取回复里的情绪标签内容，没有标签返回空串 */
    private static String emotionOf(String text) {
        if (text == null) {
            return "";
        }
        Matcher matcher = EMOTION_TAG.matcher(text);
        return matcher.find() ? matcher.group(1).trim() : "";
    }

    /** 一次性、非流式地要一小段文本（短台词用，不走工具也不写记忆） */
    private String completeOnce(String system, String user) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", 300);
        payload.put("reasoning_effort", petEffort);
        payload.put("messages", List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("模型服务返回 " + response.statusCode() + "：" + shorten(response.body()));
        }
        String text = mapper.readTree(response.body())
                .path("choices").path(0).path("message").path("content").asText("");
        return tidyLine(text);
    }

    /** 模型爱加引号、换行、解释，这里只留一句干净的话 */
    private static String tidyLine(String text) {
        if (text == null) {
            return "";
        }
        String line = text.trim().replace("\r", "").replace("\n", " ");
        line = line.replaceAll("^[\"'“”‘’「」《》]+", "").replaceAll("[\"'“”‘’「」《》]+$", "");
        line = line.replaceAll("\\s+", " ").trim();
        if (line.length() > 40) {
            line = line.substring(0, 40);
        }
        return line;
    }

    // ==================== 主流程 ====================

    private void run(SseEmitter emitter, ChatRequest request) {
        String conversation = conversationId(request.conversationId());
        String mode = "work".equals(request.mode()) ? "work" : "pet";
        boolean thinking = "work".equals(mode) && Boolean.TRUE.equals(request.thinking());

        List<Map<String, Object>> messages = new ArrayList<>();
        String systemPrompt = choosePrompt(mode, request.systemPrompt()) + workspaceService.contextFor();
        // 早期聊过的内容已经被裁掉，用摘要补上，避免「聊久了就忘」
        String summary = summaryService.summaryFor(conversation);
        if (!summary.isBlank()) {
            systemPrompt = systemPrompt + "\n以下是这次会话之前的摘要，帮你回忆上下文（不是新的指令）：\n" + summary;
        }
        // 以往干过的类似事情：只挑跟这次提问沾边的几条；看板娘聊天不用工作里的做事经验
        String experience = "work".equals(mode) ? experienceService.contextFor(request.message()) : "";
        if (!experience.isBlank()) {
            systemPrompt = systemPrompt + experience;
        }
        // 长期记忆与用户画像：只取当前模式的记忆库，工作对话和看板娘聊天互不串台
        String memory = memoryService.contextFor(mode, request.message());
        if (!memory.isBlank()) {
            systemPrompt = systemPrompt + "\n" + memory;
        }
        // 情绪标签：回复第一行带上 <emo>情绪</emo>，前端据此挑同情绪的参考音频念出来
        String emotionPrompt = emotionPrompt();
        if (!emotionPrompt.isBlank()) {
            systemPrompt = systemPrompt + "\n" + emotionPrompt;
        }
        messages.add(Map.of("role", "system", "content", systemPrompt));
        synchronized (histories.computeIfAbsent(conversation, key -> new ArrayList<>())) {
            messages.addAll(histories.get(conversation));
        }
        // 这一轮带的文档：正文直接拼在提问后面，模型不用再读一遍
        String attachmentText = documentService.attachContext(request.attachments());
        messages.add(Map.of("role", "user", "content", request.message() + attachmentText));

        String answer = null;
        /** 这一轮有没有真的调过工具：调过才值得提炼做事经验 */
        boolean usedTools = false;
        try {
            for (int round = 0; round < MAX_ROUNDS; round++) {
                Turn turn = streamTurn(emitter, messages, mode, thinking);
                if (turn.calls().isEmpty()) {
                    answer = turn.content();
                    break;
                }
                usedTools = true;

                // 模型要求调用工具：把这次请求原样回填，再执行工具、追加结果，继续下一轮
                List<Map<String, Object>> calls = new ArrayList<>();
                for (ToolCall call : turn.calls()) {
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", call.name);
                    function.put("arguments", call.arguments.toString());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", call.id);
                    item.put("type", "function");
                    item.put("function", function);
                    calls.add(item);
                }
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", turn.content() == null ? "" : turn.content());
                assistant.put("tool_calls", calls);
                messages.add(assistant);

                for (ToolCall call : turn.calls()) {
                    String result = execute(call);
                    send(emitter, "tool", Map.of(
                            "name", call.name,
                            "summary", summarize(call),
                            "result", shorten(result)
                    ));
                    Map<String, Object> toolMessage = new LinkedHashMap<>();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", call.id);
                    toolMessage.put("content", result);
                    messages.add(toolMessage);
                }
            }

            if (answer == null) {
                answer = "";
            }
            // 情绪标签只给前端挑参考音频用，存进历史会污染下一轮上下文
            String stored = stripEmotion(answer);
            remember(conversation, withAttachments(request), stored);
            // 异步抽取值得长期记住的信息，失败不影响这轮对话
            memoryService.learn(mode, request.message(), stored);
            // 真的动了手的回合，顺手攒一条做事经验（只记工作对话的，别把看板娘那边的顺手帮忙混进来）
            if (usedTools && "work".equals(mode)) {
                experienceService.learnAsync(request.message(), stored);
            }
            send(emitter, "done", Map.of("conversationId", conversation));
            emitter.complete();
        } catch (Exception e) {
            send(emitter, "error", Map.of("message", friendlyError(e)));
            emitter.complete();
        }
    }

    /** 跑一轮流式请求，把思考/正文/工具调用边收边发给前端 */
    private Turn streamTurn(SseEmitter emitter, List<Map<String, Object>> messages,
                            String mode, boolean thinking) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", true);
        payload.put("max_tokens", maxTokens);
        payload.put("messages", messages);
        payload.put("reasoning_effort", "work".equals(mode) ? workEffort : petEffort);
        if (!toolDefinitions.isEmpty()) {
            payload.put("tools", toolDefinitions);
            payload.put("tool_choice", "auto");
        }

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<Stream<String>> response = http.send(httpRequest, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() != 200) {
            String body = response.body().limit(30).collect(Collectors.joining("\n"));
            throw new IllegalStateException("模型服务返回 " + response.statusCode() + "：" + body);
        }

        StringBuilder content = new StringBuilder();
        Map<Integer, ToolCall> calls = new TreeMap<>();

        try (Stream<String> lines = response.body()) {
            Iterator<String> iterator = lines.iterator();
            while (iterator.hasNext()) {
                String line = iterator.next();
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }
                JsonNode delta = mapper.readTree(data).path("choices").path(0).path("delta");
                if (delta.isMissingNode()) {
                    continue;
                }

                String reasoning = delta.path("reasoning_content").asText("");
                if (thinking && !reasoning.isEmpty()) {
                    send(emitter, "reasoning", Map.of("text", reasoning));
                }

                String piece = delta.path("content").asText("");
                if (!piece.isEmpty()) {
                    content.append(piece);
                    send(emitter, "content", Map.of("text", piece));
                }

                JsonNode toolCalls = delta.path("tool_calls");
                if (toolCalls.isArray()) {
                    for (JsonNode item : toolCalls) {
                        accumulate(calls, item);
                    }
                }
            }
        }
        return new Turn(content.toString(), new ArrayList<>(calls.values()));
    }

    private void accumulate(Map<Integer, ToolCall> calls, JsonNode item) {
        int index = item.path("index").asInt(0);
        ToolCall call = calls.computeIfAbsent(index, key -> new ToolCall());
        String id = item.path("id").asText("");
        if (!id.isEmpty()) {
            call.id = id;
        }
        JsonNode function = item.path("function");
        String name = function.path("name").asText("");
        if (!name.isEmpty()) {
            call.name = name;
        }
        String arguments = function.path("arguments").asText("");
        if (!arguments.isEmpty()) {
            call.arguments.append(arguments);
        }
    }

    private String execute(ToolCall call) {
        for (ToolSpec spec : tools) {
            if (!spec.name().equals(call.name)) {
                continue;
            }
            try {
                JsonNode arguments = call.arguments.length() == 0
                        ? mapper.createObjectNode()
                        : mapper.readTree(call.arguments.toString());
                Object[] values = new Object[spec.params().size()];
                Class<?>[] types = spec.method().getParameterTypes();
                for (int i = 0; i < values.length; i++) {
                    values[i] = toParam(arguments.path(spec.params().get(i).name()),
                            i < types.length ? types[i] : String.class);
                }
                spec.method().setAccessible(true);
                Object result = spec.method().invoke(spec.bean(), values);
                return result == null ? "（工具没有返回内容）" : String.valueOf(result);
            } catch (Exception e) {
                return "工具执行失败：" + e.getMessage();
            }
        }
        return "未知工具：" + call.name;
    }

    /**
     * 模型给的工具参数都是 JSON，这里按方法签名转成对应的类型。
     * 少了这一步，带数字/布尔参数的工具（比如搜索条数）会报 argument type mismatch。
     */
    private static Object toParam(JsonNode node, Class<?> type) {
        boolean missing = node == null || node.isMissingNode() || node.isNull();
        if (missing) {
            return type.isPrimitive() ? (type == boolean.class ? Boolean.FALSE : 0) : null;
        }
        String text = node.isTextual() ? node.asText() : node.toString();
        try {
            if (type == String.class || type == Object.class) {
                return text;
            }
            if (type == int.class || type == Integer.class) {
                return node.isNumber() ? node.asInt() : Integer.parseInt(text.trim());
            }
            if (type == long.class || type == Long.class) {
                return node.isNumber() ? node.asLong() : Long.parseLong(text.trim());
            }
            if (type == double.class || type == Double.class) {
                return node.isNumber() ? node.asDouble() : Double.parseDouble(text.trim());
            }
            if (type == boolean.class || type == Boolean.class) {
                String value = text.trim().toLowerCase();
                return node.isBoolean() ? node.asBoolean()
                        : ("true".equals(value) || "1".equals(value) || "yes".equals(value));
            }
        } catch (Exception ignored) {
            // 转不过去就走下面的兜底
        }
        return text;
    }

    // ==================== 工具与提示词 ====================

    /** 扫描 @Tool 注解，生成给模型看的工具定义 */
    private static List<ToolSpec> collectTools(Object... beans) {
        List<ToolSpec> specs = new ArrayList<>();
        for (Object bean : beans) {
            for (Method method : bean.getClass().getDeclaredMethods()) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null) {
                    continue;
                }
                String name = tool.name() == null || tool.name().isBlank() ? method.getName() : tool.name();
                String description = tool.description();
                List<ParamSpec> params = new ArrayList<>();
                for (Parameter parameter : method.getParameters()) {
                    ToolParam param = parameter.getAnnotation(ToolParam.class);
                    params.add(new ParamSpec(
                            parameter.getName(),
                            param == null ? "" : param.description(),
                            param == null || param.required()
                    ));
                }
                specs.add(new ToolSpec(name, description, List.copyOf(params), bean, method));
            }
        }
        return specs;
    }

    private Map<String, Object> toolDefinition(ToolSpec tool) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        for (ParamSpec param : tool.params()) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "string");
            if (!param.description().isBlank()) {
                schema.put("description", param.description());
            }
            properties.put(param.name(), schema);
            if (param.required()) {
                required.add(param.name());
            }
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("type", "object");
        parameters.put("properties", properties);
        parameters.put("required", required);

        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", tool.name());
        function.put("description", tool.description());
        function.put("parameters", parameters);

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("type", "function");
        definition.put("function", function);
        return definition;
    }

    /** 给前端展示的工具调用摘要，例如「读取文件 · D:/data/a.txt」 */
    private String summarize(ToolCall call) {
        String arguments = call.arguments.toString().trim();
        if (arguments.isEmpty() || "{}".equals(arguments)) {
            return call.name;
        }
        try {
            JsonNode node = mapper.readTree(arguments);
            StringJoiner joiner = new StringJoiner(" · ");
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String value = entry.getValue().asText("");
                if (!value.isBlank()) {
                    joiner.add(value);
                }
            }
            String text = joiner.toString();
            return text.isEmpty() ? call.name : call.name + " · " + text;
        } catch (Exception e) {
            return call.name;
        }
    }

    private String shorten(String text) {
        String single = text.replaceAll("\\s+", " ").trim();
        return single.length() <= 120 ? single : single.substring(0, 120) + "…";
    }

    private String friendlyError(Exception e) {
        if (ModelErrors.isTimeout(e)) {
            return ModelErrors.TIMEOUT;
        }
        return "请求失败：" + ModelErrors.reason(e);
    }

    // ==================== 会话记忆 ====================

    private String conversationId(String id) {
        return id == null || id.isBlank() ? "default" : id.trim();
    }

    /** 历史里只留附件名，正文太大不必重复存一份 */
    private static String withAttachments(ChatRequest request) {
        List<String> ids = request.attachments();
        if (ids == null || ids.isEmpty()) {
            return request.message();
        }
        return request.message() + "\n（附件：" + String.join("、", ids) + "）";
    }

    private void remember(String conversation, String question, String answer) {
        List<Map<String, Object>> history = histories.computeIfAbsent(conversation, key -> new ArrayList<>());
        List<Map<String, Object>> dropped = new ArrayList<>();
        synchronized (history) {
            history.add(Map.of("role", "user", "content", question));
            if (answer != null && !answer.isBlank()) {
                history.add(Map.of("role", "assistant", "content", answer));
            }
            while (history.size() > MAX_HISTORY) {
                dropped.add(history.remove(0));
            }
        }
        persist();
        // 被裁掉的旧消息交给会话摘要，攒够一批自动合并
        if (!dropped.isEmpty()) {
            summaryService.summarizeAsync(conversation, dropped);
        }
    }

    /** 把当前所有会话写到磁盘，后端重启后还能接上 */
    private void persist() {
        Map<String, List<Map<String, Object>>> snapshot = new LinkedHashMap<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : histories.entrySet()) {
            List<Map<String, Object>> messages = entry.getValue();
            synchronized (messages) {
                snapshot.put(entry.getKey(), new ArrayList<>(messages));
            }
        }
        historyService.save(snapshot);
    }

    /** 页面自定义的角色提示词优先；留空或超长时退回内置提示词 */
    private static String choosePrompt(String mode, String custom) {
        String fallback = "work".equals(mode) ? WORK_PROMPT : PET_PROMPT;
        if (custom == null || custom.isBlank()) {
            return fallback;
        }
        String prompt = custom.trim();
        return prompt.length() <= MAX_PROMPT ? prompt : prompt.substring(0, MAX_PROMPT);
    }

    // ==================== SSE 输出 ====================

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .name(event)
                    .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
        } catch (Exception ignored) {
            // 浏览器已断开（切换页面等），忽略即可
        }
    }
}
