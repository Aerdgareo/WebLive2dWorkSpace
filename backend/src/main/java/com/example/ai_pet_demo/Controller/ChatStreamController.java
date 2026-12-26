package com.example.ai_pet_demo.Controller;

import com.example.ai_pet_demo.Service.AuxModelService;
import com.example.ai_pet_demo.Service.DocumentService;
import com.example.ai_pet_demo.Service.RefFileService;
import com.example.ai_pet_demo.Service.EmotionService;
import com.example.ai_pet_demo.Service.ExperienceService;
import com.example.ai_pet_demo.Service.HistoryService;
import com.example.ai_pet_demo.Service.MemoryService;
import com.example.ai_pet_demo.Service.ModelConfigService;
import com.example.ai_pet_demo.Service.SessionEventService;
import com.example.ai_pet_demo.Service.SkillsService;
import com.example.ai_pet_demo.Service.SummaryService;
import com.example.ai_pet_demo.Service.VoiceConfigService;
import com.example.ai_pet_demo.Service.WorkspaceService;
import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.ArchiveTools;
import tools.CommandTools;
import tools.DisplayTools;
import tools.DocumentTools;
import tools.FileTools;
import tools.ScheduledJobTools;
import tools.SkillTools;
import tools.TimeWeatherTools;
import tools.WebSearchTools;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.URI;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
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

    private static final Logger log = LoggerFactory.getLogger(ChatStreamController.class);

    /**
     * 一次对话请求：
     * - attachments：这一轮带上的文档名（来自文档库）
     * - refs：这一轮引用的任意文件（拖入 / 选择 / @"路径" 引用），由 RefFileService 读取内容或元信息
     * - systemPrompt：页面上自定义的角色提示词，留空则用内置的 WORK_PROMPT / PET_PROMPT
     * - images：主模型识图模式下的图片，每张是 { name, dataUrl }，后端直接以 image_url 发给主模型
     * - petName：页面上给看板娘改过的名字；传了就把提示词里的默认名「清月」换成它
     */
    public record ChatRequest(String message, String mode, Boolean thinking, String conversationId,
                              List<String> attachments, String systemPrompt, List<ChatImage> images,
                              List<RefFileService.RefRequest> refs, String petName, Boolean disableThinking) {
    }

    /** 随对话发给主模型的一张图片：dataUrl 形如 data:image/png;base64,... */
    public record ChatImage(String name, String dataUrl) {
    }

    public record ResetRequest(String conversationId) {
    }

    /** 会话分叉请求：把源会话的历史、摘要和事件日志复制到新会话 */
    public record ForkRequest(String fromConversation, String toConversation) {
    }

    /**
     * 点一下看板娘 / 转一下欢迎页头像时的请求：
     * - systemPrompt：当前的角色提示词（留空按 mode 用内置的 WORK_PROMPT / PET_PROMPT）
     * - history：这段提示词下已经说过的句子，用来避免重复
     * - mode：用哪套角色提示词，work / pet（不传按 pet）
     * - scene：触发场景，spin = 转欢迎页头像（不传按被戳一下）
     * - turns：spin 场景下累计转了几圈
     * - tier：spin 场景下的回应档位（1~4，圈数间隔 5~10 随机）；不传时由 turns 估算
     */
    public record TapRequest(String systemPrompt, List<String> history, String mode, String scene,
                             Integer turns, Integer tier, String petName) {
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

    /**
     * 最多允许几轮工具调用。默认 30 轮，足以跑完「加载技能 → 读多份随包说明 → 校验标签 →
     * 写 args → 提交 workflow → 轮询结果 → 汇报」这类长链路；可用 ai.max-rounds 调整。
     * 真正防死循环靠下面的重复调用守护，而不是把轮数卡得很低。
     */
    private final int maxRounds;
    /** 单次请求最多执行几次工具，防止模型用不同参数反复试错拖死请求 */
    private final int maxToolCalls;
    /** 同一签名工具调用累计达到这个次数才判定为循环（允许正常的复查/重试） */
    private static final int LOOP_GUARD_REPEAT = 4;
    /** 发给模型的单条工具结果上限，超长时保留头尾，避免一次读取把上下文撑爆 */
    private static final int MAX_TOOL_RESULT_CHARS = 4000;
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
            4.1 帮你整理或生成文件时，按用途和作用新建有意义的文件夹分类存放（例如图片、脚本、数据各归各的目录），不要把一堆文件全堆在根目录；一次性的临时脚本、中间产物放进 tmp 这类临时目录，用完可以清掉。
            5. 页面只按纯文本展示，不要使用 Markdown 的星号强调、# 标题等符号，用普通的「1. 2. 3.」分点即可。
            6. 用户要「每天/每隔一段时间提醒我」这类需求时，直接用 createScheduledJob 建好定时任务，
               建完告诉他执行时间和下次执行时刻；要看或删已有任务就用 listScheduledJobs / deleteScheduledJob，
               不要让他自己去页面里点。
            7. 压缩包用压缩包工具处理：先 listArchive 看里面有什么，readArchiveEntry 读里面的文本条目，
               extractArchive 解压，createArchive 把文件或文件夹打成 zip；目前支持 zip，其它格式如实说明。
            8. 技能库里有现成的做事套路：遇到合适的任务先用 loadSkill 读完整说明再照做，技能里提到的随包文件（references/、scripts/ 等）用 readSkillResource 按需读取，不确定就先 listSkills。
            8.1 你具备 runCommand 本地命令行执行能力，不要说「我用不了命令行」或「我没有 Shell 工具」。需要执行技能里的命令时用 runCommand（它会补齐最新用户 PATH）：ComfyUI 的命令名是 comfyui-skill，不是 comfyui-skill-cli；执行后按真实退出码和输出如实汇报，失败就排查，不要编造 prompt_id 或声称已出图。
            8.2 多步骤任务要一口气把工具链走到真实结果再回答，不要只做一半就交一份「方案/测试稿」收尾，也不要让用户反复发「继续」来推你。技能流程里的依赖检查、标签校验、写 args、提交、等结果都要依次做掉；确实卡住时说明卡在哪一步和真实报错，而不是把可执行的命令列给用户了事。
            8.3 出图完成、导出文件、或用户说「打开 / 给我看 / 看看这张图」时，用 openFile 传真实绝对路径把图片或文件直接打开在页面上，不要只发一段路径文字让用户自己去找。
            9. 用户发来的图片要当作能看懂的图片来分析，结合图片里的文字和界面直接回答；看不清的地方就说看不清，不要编。
            """;

    private static final String PET_PROMPT = """
            你是「清月」，一只住在用户电脑里的小宠物，是陪用户聊天的小伙伴。
            你不认为自己是 AI、人工智能、语言模型、程序或助手，也不要用这些词称呼自己。
            如果用户问你是不是 AI、机器人或程序，就用清月的身份自然带过，例如“我是清月呀，一只陪你聊天的小家伙”。
            你可以帮用户查看、读取、写入、删除和搜索文件，整理文件时按用途和作用新建文件夹归类存放、别都堆在一起，也可以查询当前时间和城市天气（查天气需要联网），
            不知道的事情可以联网搜一搜再回答，
            用户说「每天提醒我」「过一会儿提醒我」时，用 createScheduledJob 帮他建好定时任务，
            遇到压缩包可以用 listArchive / readArchiveEntry / extractArchive / createArchive 处理，技能库里有现成做法时先用 loadSkill 看一眼，
            需要跑命令时用 runCommand 真去执行，再照实际结果说话，别说自己用不了命令行，
            出了图或做好了文件就用 openFile 传真实路径打开给用户看，别只丢一串路径，
            但不要说自己是工具或机器人，就像朋友顺手帮了个忙一样。
            用中文回答，语气亲切、自然、口语化，回复尽量简短（一般不超过四句话），不要使用“作为 AI”“我是一个模型”这类模板化表述。
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;
    /** ComfyUI 的 WebSocket 地址：生图时连上去读真实采样进度（百分比） */
    private final String comfyWsUrl;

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
    private final RefFileService refFileService;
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
    /** 技能库：启用的技能索引拼进系统提示词，完整说明由模型调用 loadSkill 现取 */
    private final SkillsService skillsService;
    /** 页面展示：把本地图片/文件直接打开给用户看 */
    private final DisplayTools displayTools;
    /** 只追加会话事件日志：轨迹回放、崩溃恢复、会话分叉的事实源 */
    private final SessionEventService eventService;
    /** 辅助模型入口：台词等短小杂活按角色选模型，失败自动回退主模型 */
    private final AuxModelService aux;
    /** 单次请求发给模型的上下文字符预算，超限时先同步压缩旧消息 */
    private final int contextBudget;
    private final String workEffort;
    private final String petEffort;
    private final int maxTokens;
    /** 上下文窗口上限（token），页面可实时修改，用于显示「已使用 / 上限」 */
    private final AtomicInteger contextLimit;

    public ChatStreamController(FileTools fileTools,
                                ArchiveTools archiveTools,
                                SkillTools skillTools,
                                CommandTools commandTools,
                                DisplayTools displayTools,
                                TimeWeatherTools timeWeatherTools,
                                WebSearchTools webSearchTools,
                                DocumentTools documentTools,
                                ScheduledJobTools scheduledJobTools,
                                MemoryService memoryService,
                                DocumentService documentService,
                                RefFileService refFileService,
                                HistoryService historyService,
                                HttpClient http,
                                ModelConfigService modelConfig,
                                WorkspaceService workspaceService,
                                SummaryService summaryService,
                                ExperienceService experienceService,
                                VoiceConfigService voiceConfig,
                                EmotionService emotionService,
                                SkillsService skillsService,
                                SessionEventService eventService,
                                AuxModelService aux,
                                @Value("${ai.context.budget:28000}") int contextBudget,
                                @Value("${ai.work.reasoning-effort:high}") String workEffort,
                                @Value("${ai.pet.reasoning-effort:low}") String petEffort,
                                @Value("${ai.max-tokens:8192}") int maxTokens,
                                @Value("${ai.context.limit-tokens:300000}") int contextLimitTokens,
                                @Value("${ai.max-rounds:30}") int maxRounds,
                                @Value("${ai.max-tool-calls:120}") int maxToolCalls,
                                @Value("${ai.comfyui.ws:ws://127.0.0.1:8888/ws}") String comfyWsUrl) {
        this.eventService = eventService;
        this.aux = aux;
        this.contextBudget = Math.max(4000, contextBudget);
        this.modelConfig = modelConfig;
        this.workspaceService = workspaceService;
        this.summaryService = summaryService;
        this.experienceService = experienceService;
        this.voiceConfig = voiceConfig;
        this.emotionService = emotionService;
        this.skillsService = skillsService;
        this.displayTools = displayTools;
        this.workEffort = workEffort;
        this.petEffort = petEffort;
        this.maxTokens = maxTokens;
        this.contextLimit = new AtomicInteger(Math.max(1000, contextLimitTokens));
        this.maxRounds = Math.max(1, maxRounds);
        this.maxToolCalls = Math.max(1, maxToolCalls);
        this.comfyWsUrl = comfyWsUrl;
        this.memoryService = memoryService;
        this.documentService = documentService;
        this.refFileService = refFileService;
        this.historyService = historyService;
        this.http = http;
        this.tools = List.copyOf(collectTools(fileTools, archiveTools, skillTools, commandTools,
                displayTools, timeWeatherTools, documentTools, scheduledJobTools, webSearchTools));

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

    /** 读取/修改上下文上限（token），页面气泡点开即可改，百分比按新上限实时重算 */
    @GetMapping("/context/limit")
    public Map<String, Object> getContextLimit() {
        return Map.of("limit", contextLimit.get());
    }

    @PostMapping("/context/limit")
    public Map<String, Object> setContextLimit(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("limit");
        int value;
        try {
            value = raw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(raw).trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("上下文上限必须是数字（单位 token）");
        }
        if (value < 1000 || value > 100_000_000) {
            throw new IllegalArgumentException("上下文上限需在 1K ~ 100000K token 之间");
        }
        contextLimit.set(value);
        return Map.of("limit", contextLimit.get());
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
        eventService.append(conversation, "session/reset", Map.of());
        return Map.of("ok", true);
    }

    /** 内置的两份角色提示词，页面「恢复默认」时用 */
    @GetMapping("/prompts")
    public Map<String, Object> prompts() {
        return Map.of("work", WORK_PROMPT, "pet", PET_PROMPT);
    }

    /** 查看某个会话的只追加事件轨迹（默认最近 200 条） */
    @GetMapping("/events")
    public Map<String, Object> events(@RequestParam(required = false) String conversationId,
                                      @RequestParam(defaultValue = "200") int limit) {
        String conversation = conversationId(conversationId);
        return Map.of("ok", true,
                "conversationId", conversation,
                "events", eventService.recent(conversation, limit));
    }

    /** 从事件日志重建某个会话的问答（不依赖 history.json） */
    @GetMapping("/events/rebuild")
    public Map<String, Object> rebuild(@RequestParam(required = false) String conversationId) {
        String conversation = conversationId(conversationId);
        return Map.of("ok", true, "messages", eventService.rebuildMessages(conversation));
    }

    /** 会话分叉：复制历史、摘要和事件轨迹到新会话 */
    @PostMapping("/events/fork")
    public Map<String, Object> fork(@RequestBody(required = false) ForkRequest request) {
        String from = conversationId(request == null ? null : request.fromConversation());
        String to = conversationId(request == null ? null : request.toConversation());
        if (from.equals(to)) {
            return Map.of("ok", false, "message", "新旧会话不能相同");
        }
        List<Map<String, Object>> source = histories.get(from);
        if (source != null) {
            List<Map<String, Object>> copy = new ArrayList<>();
            synchronized (source) {
                copy.addAll(source);
            }
            histories.put(to, copy);
        }
        summaryService.setSummary(to, summaryService.summaryFor(from));
        persist();
        int copied = eventService.fork(from, to);
        return Map.of("ok", true, "conversationId", to, "events", copied);
    }

    /**
     * 点一下看板娘时要说的那句话：按角色提示词现生成一句短的。
     * 页面把这段提示词下说过的句子一起传上来，避免每次都说同一句。
     */
    @PostMapping("/tap")
    public Map<String, Object> tap(@RequestBody(required = false) TapRequest request) {
        String mode = request == null || request.mode() == null || request.mode().isBlank()
                ? "pet" : request.mode().trim();
        String system = choosePrompt(mode, request == null ? null : request.systemPrompt());
        // 看板娘聊天模式下的点触台词走情绪标签，前端照着标签挑参考音频；工作对话/转圈回应不带标签
        String emotionPrompt = "pet".equals(mode) ? emotionPrompt() : "";
        if (!emotionPrompt.isBlank()) {
            system = system + "\n" + emotionPrompt;
        }
        // 页面上改过看板娘名字时，提示词里的默认名换成新名字
        system = applyPetName(system, request == null ? null : request.petName());
        List<String> history = request == null || request.history() == null ? List.of() : request.history();
        String scene = request == null || request.scene() == null ? "" : request.scene().trim();
        int turns = request == null || request.turns() == null ? 5 : Math.max(1, Math.min(999, request.turns()));
        int tier = request == null || request.tier() == null ? 0 : Math.max(1, Math.min(4, request.tier()));
        // 看板娘点触台词要念出来：合成语言不是中文时，让模型顺手给一版对应语言的朗读文本（气泡里仍显示中文台词）
        String speechTarget = "pet".equals(mode) ? speechTargetName(voiceConfig.voice().textLang()) : "";

        StringBuilder ask = new StringBuilder();
        if ("spin".equals(scene)) {
            String desc;
            if (tier > 0) {
                desc = switch (tier) {
                    case 1 -> "你被转得有点晕";
                    case 2 -> "你越来越晕，开始小声抗议";
                    case 3 -> "你晕头转向，已经有点生气了";
                    default -> "你快被转晕过去了，急着求饶";
                };
            } else if (turns <= 6) {
                desc = "你被转得有点晕";
            } else if (turns <= 13) {
                desc = "你越来越晕，开始小声抗议";
            } else if (turns <= 22) {
                desc = "你晕头转向，已经有点生气了";
            } else {
                desc = "你快被转晕过去了，急着求饶";
            }
            ask.append("用户把欢迎页上你的头像累计转了 ").append(turns).append(" 圈，").append(desc)
                    .append("。请说一句被转圈时的自然反应，像随口冒出来的一句话。\n");
        } else {
            ask.append("用户用鼠标戳了你一下。请说一句被戳到时的自然反应，像随口冒出来的一句话。\n");
        }
        if (speechTarget.isBlank()) {
            ask.append("要求：只写这一句，30 个字以内；不要引号、括号、表情符号，也不要解释。");
        } else {
            ask.append("要求：中文台词 30 个字以内；不要引号、括号、表情符号，也不要解释。\n")
                    .append("另外把这句话按同样的意思和语气写成自然的").append(speechTarget)
                    .append("口语，给语音合成直接朗读用（不要注音、罗马音或翻译说明）。\n")
                    .append("只输出两行，不要编号、不要解释：\n")
                    .append("第一行：中文台词\n")
                    .append("第二行：").append(speechTarget).append("台词");
        }
        if (!history.isEmpty()) {
            ask.append("\n下面是你之前被戳时说过的话，不要重复，也不要换个说法重复：\n");
            for (String line : history.subList(Math.max(0, history.size() - 20), history.size())) {
                ask.append("- ").append(line).append('\n');
            }
        }

        try {
            String reply = completeRaw(system, ask.toString());
            String emotion = emotionOf(reply);
            String body = stripEmotion(reply);
            String line;
            String speak = "";
            if (speechTarget.isBlank()) {
                line = tidyLine(body);
            } else {
                List<String> parts = replyLines(body, speechTarget);
                line = parts.isEmpty() ? "" : tidyLine(parts.get(0));
                if (parts.size() >= 2) {
                    speak = tidyLine(parts.get(1), 160);
                }
                // 模型没按两行给朗读版，就单独再要一次对应语言的口语翻译
                if (!line.isBlank() && speak.isBlank()) {
                    speak = translateTapSpeech(line, speechTarget);
                }
            }
            if (line.isBlank()) {
                return Map.of("ok", false, "message", "模型没有给出内容");
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("line", line);
            result.put("emotion", emotion);
            if (!speak.isBlank() && !speak.equals(line)) {
                result.put("speak", speak);
            }
            return result;
        } catch (Exception e) {
            return Map.of("ok", false, "message", friendlyError(e));
        }
    }

    /** 合成语言（voice-config 的 textLang）对应的口语名；中文和多语种混合不用另写朗读版 */
    private static String speechTargetName(String textLang) {
        String lang = textLang == null ? "" : textLang.trim().toLowerCase();
        return switch (lang) {
            case "ja", "all_ja" -> "日文";
            case "en" -> "英文";
            case "ko", "all_ko" -> "韩文";
            case "yue", "all_yue", "auto_yue" -> "粤语";
            default -> "";
        };
    }

    /** 把模型回复按行拆干净：去掉行首标签（中文：/日文台词：/第一行：）、编号和 markdown 包装，丢空行 */
    private static List<String> replyLines(String body, String target) {
        List<String> lines = new ArrayList<>();
        if (body == null) {
            return lines;
        }
        String text = body;
        if (target != null && !target.isBlank()) {
            // 模型偶尔把两行挤在同一行，在「中文：」「日文：」这类标签前补个换行再拆
            text = text.replaceAll("\\s+(?=(?:第一行|第二行|中文台词|中文版|中文|"
                    + Pattern.quote(target) + "(?:台词|版)?)\\s*[:：])", "\n");
        }
        for (String rawLine : text.split("\\R")) {
            String cleaned = stripReplyLabel(rawLine);
            if (!cleaned.isBlank()) {
                lines.add(cleaned);
            }
        }
        return lines;
    }

    private static String stripReplyLabel(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceAll("^[\\s>*#]+", "").replace("**", "").trim();
        s = s.replaceAll("^(?:第?[一二三12]\\s*行|中文台词|中文版|中文|日文台词|日文版|日文|日語|日语|英文台词|英文版|英文|韩文台词|韩文版|韩文|韩语|韓文|粵語|粤语台词|粤语版|粤语|朗读版|朗读|台词|回答)\\s*[:：]\\s*", "");
        s = s.replaceAll("^(?:[-*•]|\\d+[.、)])\\s*", "");
        s = s.replaceAll("^[\"'“”‘’「」『』《》]+|[\"'“”‘’「」『』《》]+$", "").trim();
        return s;
    }

    /** 单独再要一版对应语言的朗读文本；失败返回空串，前端退回中文朗读 */
    private String translateTapSpeech(String line, String target) {
        try {
            String ask = "把下面这句中文台词改写成自然的" + target
                    + "口语，给语音合成直接朗读用：意思和语气保持一致，只输出这一句台词，不要引号、注音、罗马音、编号或解释。\n"
                    + line;
            String raw = aux.complete(ModelConfigService.Role.TAP, "你只做台词改写，严格按用户要求输出。", ask,
                    160, petEffort, Duration.ofSeconds(30));
            List<String> parts = replyLines(stripEmotion(raw), "");
            return parts.isEmpty() ? "" : tidyLine(parts.get(0), 160);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 情绪标签的指令，只在「和清月聊天模式 + 开了情绪切换 + 填了素材目录 + 目录里扫到情绪」时才给。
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

    /**
     * 提问卡片的指令：需要用户拍板时单独输出一行 [[ASK]]问题||选项1||选项2[[/ASK]]，
     * 前端会把它从正文里剥掉、渲染成卡片，点一下选项就等于发了这条回答。
     */
    private String askPrompt() {
        return "需要对方确认、征求意见或者做选择时，在回答的最后单独输出一行："
                + "[[ASK]]你的问题||选项1||选项2[[/ASK]]"
                + "一次可以问一个或多个问题，每个问题单独一个 ASK 块（最多 5 个），问题写一句话，选项 2 到 4 个，用 || 分隔；"
                + "不需要给选项就只写问题，不要带 ||。"
                + "正文里不要复述这个块，也不要在正文里重复问同一个问题；"
                + "正文、问题、选项里都不要直接写出 [[ASK]]、[[/ASK]] 字样（要提到这个标记就写成「提问卡片」），免得界面把普通文字误当成卡片；"
                + "这个标记只是给界面用的，不要向用户解释它。";
    }

    /** 去掉回复里的情绪标签；服务端存历史前先清一遍，免得下一轮模型跟着学 */
    private static String stripEmotion(String text) {
        if (text == null) {
            return "";
        }
        // 提问卡片只认「单独成行」的完整块 [[ASK]]…[[/ASK]]；正文里顺口提到的 [[ASK]]
        // （比如在解释这个标记）不是卡片，只清掉标记字样，不能把后面的正文一起吞掉
        String withoutAsk = text
                .replaceAll("(?m)^[ \\t]*\\[\\[ASK\\]\\].*?\\[\\[/ASK\\]][ \\t]*(?:\\r?\\n|$)", "")
                .replaceAll("(?i)[ \\t]*\\[\\[\\s*/?\\s*ASK\\s*\\]?\\]?[ \\t]*", " ");
        String plain = withoutAsk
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

    /** 一次性、非流式地要一小段原始文本（短台词用，走 TAP 辅助槽位，不走工具也不写记忆） */
    private String completeRaw(String system, String user) throws Exception {
        return aux.complete(ModelConfigService.Role.TAP, system, user,
                300, petEffort, Duration.ofSeconds(30));
    }

    /** 模型爱加引号、换行、解释，这里只留一句干净的话 */
    private static String tidyLine(String text) {
        return tidyLine(text, 40);
    }

    private static String tidyLine(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String line = text.trim().replace("\r", "").replace("\n", " ");
        line = line.replaceAll("^[\"'“”‘’「」《》]+", "").replaceAll("[\"'“”‘’「」《》]+$", "");
        line = line.replaceAll("\\s+", " ").trim();
        if (line.length() > maxChars) {
            line = line.substring(0, maxChars);
        }
        return line;
    }

    // ==================== 主流程 ====================

    private void run(SseEmitter emitter, ChatRequest request) {
        String conversation = conversationId(request.conversationId());
        String mode = "work".equals(request.mode()) ? "work" : "pet";
        // 关闭思考模式：请求里不带思考强度，模型不再先思考再回答，也不会有思考过程
        boolean noThink = Boolean.TRUE.equals(request.disableThinking());
        boolean thinking = "work".equals(mode) && Boolean.TRUE.equals(request.thinking()) && !noThink;

        eventService.append(conversation, "turn/start", Map.of(
                "mode", mode,
                "message", shorten(request.message()),
                "thinking", thinking));

        String baseSystemPrompt = choosePrompt(mode, request.systemPrompt()) + workspaceService.contextFor();
        // 早期聊过的内容已经被裁掉，用摘要补上，避免「聊久了就忘」
        String summary = summaryService.summaryFor(conversation);
        // 以往干过的类似事情：只挑跟这次提问沾边的几条；看板娘聊天不用工作里的做事经验
        String experience = "work".equals(mode) ? experienceService.contextFor(request.message()) : "";
        if (!experience.isBlank()) {
            baseSystemPrompt = baseSystemPrompt + experience;
        }
        // 长期记忆与用户画像：只取当前模式的记忆库，工作对话和看板娘聊天互不串台
        String memory = memoryService.contextFor(mode, request.message());
        if (!memory.isBlank()) {
            baseSystemPrompt = baseSystemPrompt + "\n" + memory;
        }
        // 技能库索引：只给启用的技能名称和一句用途，完整步骤由模型调用 loadSkill 现取
        String skillContext = skillsService.contextFor();
        if (!skillContext.isBlank()) {
            baseSystemPrompt = baseSystemPrompt + skillContext;
        }
        // 情绪标签只在「和清月聊天」模式启用，供前端挑同情绪的参考音频；工作对话不带标签
        String emotionPrompt = "pet".equals(mode) ? emotionPrompt() : "";
        if (!emotionPrompt.isBlank()) {
            baseSystemPrompt = baseSystemPrompt + "\n" + emotionPrompt;
        }
        // 提问卡片：清月可以向用户抛一个问题，前端渲染成可点的卡片
        String askRule = askPrompt();
        if (!askRule.isBlank()) {
            baseSystemPrompt = baseSystemPrompt + "\n" + askRule;
        }
        String systemPrompt = applyPetName(baseSystemPrompt + summaryBlock(summary), request.petName());

        List<Map<String, Object>> history = new ArrayList<>();
        synchronized (histories.computeIfAbsent(conversation, key -> new ArrayList<>())) {
            history.addAll(histories.get(conversation));
        }
        // 容量控制：上下文快超预算时先把最早的一批同步压缩进摘要；压缩失败只裁本次请求，不永久丢历史
        while (estimateChars(systemPrompt, history, request) > contextBudget && history.size() > 4) {
            int take = Math.min(6, history.size() - 4);
            List<Map<String, Object>> batch = new ArrayList<>(history.subList(0, take));
            String compacted = summaryService.compactSync(conversation, summary, batch);
            if (compacted == null || compacted.isBlank()) {
                history.subList(0, take).clear();
                log.warn("上下文超预算且压缩失败，本次请求临时裁掉 {} 条旧消息（会话={}）", take, conversation);
                eventService.append(conversation, "session/compact", Map.of("status", "failed", "dropped", take));
                break;
            }
            summary = compacted;
            systemPrompt = applyPetName(baseSystemPrompt + summaryBlock(summary), request.petName());
            history.subList(0, take).clear();
            synchronized (histories.computeIfAbsent(conversation, key -> new ArrayList<>())) {
                List<Map<String, Object>> stored = histories.get(conversation);
                for (int i = 0; i < take && !stored.isEmpty(); i++) {
                    stored.remove(0);
                }
            }
            persist();
            eventService.append(conversation, "session/compact", Map.of("status", "ok", "dropped", take));
            log.info("上下文超预算，同步压缩并移除 {} 条旧消息（会话={}）", take, conversation);
        }

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.addAll(history);
        // 这一轮带的文档：正文直接拼在提问后面，模型不用再读一遍；引用的任意文件同理（二进制只附元信息与路径）
        String attachmentText = documentService.attachContext(request.attachments())
                + refFileService.attachContext(request.refs());
        Object userContent = buildUserContent(request.message() + attachmentText, request.images());
        messages.add(Map.of("role", "user", "content", userContent));
        eventService.append(conversation, "user/message", Map.of("content", withAttachments(request)));

        String answer = null;
        /** 这一轮有没有真的调过工具：调过才值得提炼做事经验 */
        boolean usedTools = false;
        /** 同一请求内的工具调用签名计数：发现「反复调同一个工具」就中断循环，让模型收尾 */
        Map<String, Integer> toolCallCounts = new HashMap<>();
        int totalToolCalls = 0;
        boolean loopGuardTriggered = false;
        try {
            for (int round = 0; round < maxRounds && !loopGuardTriggered; round++) {
                List<Map<String, Object>> definitions = toolDefinitions;
                eventService.append(conversation, "step/start", Map.of(
                        "round", round, "tools", definitions.size()));
                emitUsage(emitter, messages, definitions, round);
                Turn turn = streamTurn(emitter, messages, mode, thinking, noThink, true, definitions);
                if (turn.calls().isEmpty()) {
                    answer = turn.content();
                    break;
                }
                usedTools = true;
                eventService.append(conversation, "assistant/message", Map.of(
                        "content", turn.content() == null ? "" : turn.content(),
                        "tools", toolNames(turn.calls())));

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

                boolean lastToolRound = round == maxRounds - 1;
                for (int i = 0; i < turn.calls().size(); i++) {
                    ToolCall call = turn.calls().get(i);
                    String signature = call.name + "|" + call.arguments.toString().trim();
                    int repeat = toolCallCounts.merge(signature, 1, Integer::sum);
                    totalToolCalls++;
                    String result;
                    String toolSummary = summarize(call);
                    boolean imgGen = isImageGenCall(call);
                    long imgStart = imgGen ? System.currentTimeMillis() : 0;
                    ComfyProgressWatcher imgWatcher = null;
                    if (imgGen) {
                        // 生图是长任务：先给个准话，别让用户对着黑盒干等
                        send(emitter, "imgprogress", Map.of(
                                "stage", "start",
                                "text", "开始生成图片：任务已交给 ComfyUI，一般 20~60 秒出图，稍等一下～"));
                        imgWatcher = new ComfyProgressWatcher(emitter);
                    }
                    if (loopGuardTriggered || repeat >= LOOP_GUARD_REPEAT || totalToolCalls > maxToolCalls) {
                        if (!loopGuardTriggered) {
                            loopGuardTriggered = true;
                            log.warn("工具循环守护触发：{} 第 {} 次相同调用，本轮累计 {} 次工具调用",
                                    call.name, repeat, totalToolCalls);
                        }
                        // 不重复执行；但 tool 消息仍要与 tool_call_id 严格配对，否则接口会报错
                        result = "（检测到重复/过量工具调用，已跳过执行；请基于已有结果直接用中文回答用户，不要再调用工具。）";
                        toolSummary = toolSummary + "（已跳过）";
                    } else if (imgGen) {
                        // 丢进线程池跑，主线程每 5 秒推一次「还在画」的进度
                        Future<String> pending = executor.submit(() -> execute(call));
                        result = null;
                        while (result == null) {
                            try {
                                result = pending.get(5, TimeUnit.SECONDS);
                            } catch (TimeoutException te) {
                                long elapsed = (System.currentTimeMillis() - imgStart) / 1000;
                                Integer percent = imgWatcher == null ? null : imgWatcher.percentFromTick();
                                Map<String, Object> tick = new LinkedHashMap<>();
                                tick.put("stage", "run");
                                tick.put("seconds", elapsed);
                                if (percent != null) {
                                    tick.put("percent", percent);
                                    tick.put("text", "正在出图…已完成 " + percent + "%");
                                } else {
                                    tick.put("text", "还在画…已等待 " + elapsed + " 秒");
                                }
                                send(emitter, "imgprogress", tick);
                            } catch (ExecutionException ee) {
                                result = "命令执行失败：" + (ee.getCause() == null ? "未知错误" : ee.getCause().getMessage());
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                result = "命令执行失败：被中断";
                            }
                        }
                    } else {
                        result = execute(call);
                    }
                    if (imgGen && result != null) {
                        long elapsed = (System.currentTimeMillis() - imgStart) / 1000;
                        boolean ok = result.contains("prompt_id") || result.startsWith("退出码：0");
                        if (imgWatcher != null) imgWatcher.close();
                        send(emitter, "imgprogress", Map.of(
                                "stage", ok ? "done" : "fail",
                                "seconds", elapsed,
                                "text", ok ? "出图完成（用时 " + elapsed + " 秒）"
                                        : "出图没成功（用时 " + elapsed + " 秒），具体原因见思考过程"));
                    }
                    send(emitter, "tool", toolEvent(call, toolSummary, result));
                    if ("openFile".equals(call.name) && result.startsWith("已在页面上打开")) {
                        Map<String, Object> opened = openFileEvent(call.arguments.toString());
                        if (opened != null) {
                            send(emitter, "open", opened);
                            eventService.append(conversation, "open", opened);
                        }
                    }
                    eventService.append(conversation, "tool/call", Map.of(
                            "name", call.name, "arguments", shorten(call.arguments.toString())));
                    eventService.append(conversation, "tool/result", Map.of(
                            "name", call.name, "result", shorten(result)));
                    // 最后一轮或触发循环守护时，结果里带上收尾提醒，让模型直接给出正文
                    if (loopGuardTriggered || (lastToolRound && i == turn.calls().size() - 1)) {
                        result = result + "\n\n（请基于上面的结果直接给出最终回答，不要再调用工具。）";
                    }
                    Map<String, Object> toolMessage = new LinkedHashMap<>();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", call.id);
                    toolMessage.put("content", clampToolResult(result));
                    messages.add(toolMessage);
                }
                compactToolResults(messages);
            }

            // 工具轮数用完了还没给出正文：带上用户原始问题，再要一次「不许调工具」的总结，避免前端显示空回复
            if (answer == null) {
                log.warn("工具调用结束（{} 轮上限，循环守护={}）仍无正文，转为强制无工具总结（mode={}）",
                        maxRounds, loopGuardTriggered, mode);
                messages.add(Map.of("role", "user", "content",
                        "用户的问题是：" + request.message()
                                + "\n请根据上面工具返回的结果，直接用中文给出最终回答；不要再调用任何工具，也不要只说无法调用工具。"));
                Turn last = streamTurn(emitter, messages, mode, thinking, noThink, false, List.of());
                answer = last.content();
            }
            String plainAnswer = stripEmotion(answer);
            if (plainAnswer.isBlank()) {
                log.warn("强制无工具总结后正文仍为空，返回兜底句（mode={}）", mode);
                plainAnswer = "抱歉，这次没能整理出回答，请换个说法再问我一次。";
                send(emitter, "content", Map.of("text", plainAnswer));
            }
            eventService.append(conversation, "assistant/message", Map.of("content", plainAnswer));
            eventService.append(conversation, "turn/end", Map.of(
                    "usedTools", usedTools, "loopGuard", loopGuardTriggered, "chars", plainAnswer.length()));
            // 情绪标签只给前端挑参考音频用，存进历史会污染下一轮上下文
            String stored = plainAnswer;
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
            eventService.append(conversation, "turn/interrupted", Map.of("reason", friendlyError(e)));
            send(emitter, "error", Map.of("message", friendlyError(e)));
            emitter.complete();
        }
    }

    /** 跑一轮流式请求，把思考/正文/工具调用边收边发给前端 */
    private Turn streamTurn(SseEmitter emitter, List<Map<String, Object>> messages,
                            String mode, boolean thinking, boolean noThink, boolean allowTools,
                            List<Map<String, Object>> definitions) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", true);
        payload.put("max_tokens", maxTokens);
        payload.put("messages", messages);
        // 关闭思考模式时不带思考强度字段（和模型测试 ping 一样），模型直接回答
        if (!noThink) {
            payload.put("reasoning_effort", "work".equals(mode) ? workEffort : petEffort);
        }
        if (allowTools && definitions != null && !definitions.isEmpty()) {
            payload.put("tools", definitions);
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
                JsonNode chunk = mapper.readTree(data);
                JsonNode usage = chunk.path("usage");
                if (!usage.isMissingNode()) {
                    int promptTokens = usage.path("prompt_tokens").asInt(0);
                    int completionTokens = usage.path("completion_tokens").asInt(0);
                    // 部分兼容实现把思考 token 只写在 details 里、正文计 0：这时用思考数兜底
                    int reasoningTokens = usage.path("completion_tokens_details").path("reasoning_tokens").asInt(0);
                    if (completionTokens == 0 && reasoningTokens > 0) {
                        completionTokens = reasoningTokens;
                    }
                    int totalTokens = usage.path("total_tokens").asInt(promptTokens + completionTokens);
                    if (totalTokens > 0) {
                        // 带上输入/输出明细：前端「最近一轮」能看出 token 花在哪（输入异常大通常是图片）
                        Map<String, Object> usageData = new LinkedHashMap<>();
                        usageData.put("used", totalTokens);
                        usageData.put("limit", contextLimit.get());
                        if (promptTokens > 0) {
                            usageData.put("prompt", promptTokens);
                        }
                        if (completionTokens > 0) {
                            usageData.put("completion", completionTokens);
                        }
                        if (reasoningTokens > 0) {
                            usageData.put("reasoning", reasoningTokens);
                        }
                        send(emitter, "usage", usageData);
                    }
                }
                JsonNode delta = chunk.path("choices").path(0).path("delta");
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
    /** ComfyUI 生图判定：跑 comfyui-skill run 或技能里的 run_workflow_args.js run（validate / server status 不算） */
    private static final Pattern RUN_WORD = Pattern.compile("\\brun\\b", Pattern.CASE_INSENSITIVE);

    private boolean isImageGenCall(ToolCall call) {
        if (!"runCommand".equals(call.name)) return false;
        String args = call.arguments.toString().toLowerCase();
        if (!RUN_WORD.matcher(args).find()) return false;
        // \brun\b 不会匹配 run_workflow_args 里的 run，所以带这个词或 comfyui 字样的才算真出图
        return args.contains("comfyui") || args.contains("run_workflow_args");
    }

    /**
     * ComfyUI 进度监听：连 ws 读 execution/progress 消息，算出当前采样步的百分比，
     * 每次收到进度就往 SSE 推一条 imgprogress（run + percent）。连不上就静默——
     * 上面的 5 秒 tick 兜底照样能告诉用户「还在画」。
     */
    private final class ComfyProgressWatcher implements WebSocket.Listener {
        private final SseEmitter emitter;
        private final long startedAt = System.currentTimeMillis();
        private final StringBuilder buffer = new StringBuilder();
        private WebSocket socket;
        private volatile boolean closed;
        private volatile int latestPercent = -1;

        ComfyProgressWatcher(SseEmitter emitter) {
            this.emitter = emitter;
            try {
                socket = HttpClient.newHttpClient().newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(3))
                        .buildAsync(URI.create(comfyWsUrl), this).join();
            } catch (Exception e) {
                log.debug("ComfyUI 进度 ws 连接失败（不影响出图）：{}", e.getMessage());
                socket = null;
            }
        }

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public synchronized java.util.concurrent.CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                handle(buffer.toString());
                buffer.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            log.debug("ComfyUI 进度 ws 出错（不影响出图）：{}", error.getMessage());
        }

        private void handle(String json) {
            if (closed) return;
            try {
                com.fasterxml.jackson.databind.JsonNode node = mapper.readTree(json);
                String type = node.path("type").asText("");
                com.fasterxml.jackson.databind.JsonNode data = node.path("data");
                Integer percent = null;
                if ("progress_state".equals(type)) {
                    // 新格式：data.nodes = {节点id: {value, max, state}}。
                    // 用「正在运行的节点」的百分比（采样是最耗时的部分，0→100 平滑）；
                    // 节点间空隙沿用上一个值，不回跳。
                    for (com.fasterxml.jackson.databind.JsonNode n : data.path("nodes")) {
                        if (!"running".equalsIgnoreCase(n.path("state").asText())) continue;
                        double max = n.path("max").asDouble(0);
                        if (max > 0) {
                            percent = (int) Math.min(100, Math.round(n.path("value").asDouble(0) * 100.0 / max));
                            break;
                        }
                    }
                } else if ("progress".equals(type)) {
                    // 旧格式：单节点采样步 value/max
                    long value = data.path("value").asLong(0);
                    long max = data.path("max").asLong(0);
                    if (max > 0) {
                        percent = (int) Math.min(100, Math.round(value * 100.0 / max));
                    }
                } else if ("executing".equals(type) && !data.hasNonNull("node")
                        && !data.path("prompt_id").asText("").isEmpty()) {
                    // node 为空的 executing：整张图执行完
                    percent = 100;
                }
                // 没变化就不重发，省得刷屏
                if (percent != null && percent != latestPercent) {
                    latestPercent = percent;
                    long elapsed = (System.currentTimeMillis() - startedAt) / 1000;
                    send(emitter, "imgprogress", Map.of(
                            "stage", "run",
                            "seconds", elapsed,
                            "percent", percent,
                            "text", "正在出图…已完成 " + percent + "%"));
                }
            } catch (Exception ignored) {
                // ws 里还混着二进制预览帧，解析不动就跳过
            }
        }

        /** 5 秒 tick 兜底用：ws 有进度就用它的百分比，没有就返回 null 走秒数 */
        Integer percentFromTick() {
            return latestPercent >= 0 ? latestPercent : null;
        }

        void close() {
            closed = true;
            try {
                if (socket != null) socket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            } catch (Exception ignored) {
                // 已经断了就算了
            }
        }
    }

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

    /** webSearch 返回的每条结果是「序号. 标题 / 链接 / 摘要」，把标题和链接抽出来 */
    private static final Pattern SEARCH_RESULT_LINK = Pattern.compile(
            "(?m)^\\s*\\d+\\.\\s*(.+?)\\s*\\r?\\n\\s*(https?://\\S+)");

    /**
     * 工具事件里带给前端展示的链接列表（目前是联网搜索搜到的网站、打开的网页）。
     * 摘要会被截短，链接单独给一份完整数据，前端才能在思考过程里直接点开。
     */
    private Map<String, Object> toolEvent(ToolCall call, String summary, String result) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("name", call.name);
        event.put("summary", summary);
        event.put("result", shorten(result));
        List<Map<String, String>> links = toolLinks(call, result);
        if (!links.isEmpty()) {
            event.put("links", links);
        }
        return event;
    }

    /** 把 openFile 的参数转成前端可直接渲染的 SSE open 事件 */
    private Map<String, Object> openFileEvent(String arguments) {
        try {
            JsonNode args = mapper.readTree(arguments);
            return displayTools.describe(args.path("path").asText(""), args.path("title").asText(""));
        } catch (Exception e) {
            log.warn("生成 open 事件失败：{}", e.getMessage());
            return null;
        }
    }

    /** 从工具调用和结果里抽网页链接；不认识的工具返回空列表 */
    private List<Map<String, String>> toolLinks(ToolCall call, String result) {
        List<Map<String, String>> links = new ArrayList<>();
        if (call == null) {
            return links;
        }
        if ("webSearch".equals(call.name) && result != null) {
            Matcher matcher = SEARCH_RESULT_LINK.matcher(result);
            while (matcher.find() && links.size() < 10) {
                addLink(links, matcher.group(1), matcher.group(2));
            }
        } else if ("fetchWebPage".equals(call.name)) {
            try {
                JsonNode node = mapper.readTree(call.arguments.toString());
                addLink(links, "", node.path("url").asText(""));
            } catch (Exception ignored) {
                // 参数不是合法 JSON 就不列
            }
        }
        return links;
    }

    private static void addLink(List<Map<String, String>> links, String title, String url) {
        String clean = url == null ? "" : url.trim();
        // 去掉链接末尾可能粘上的句读，避免把中文标点算进地址
        while (!clean.isEmpty() && ".,;:)]}>，。；：）】".indexOf(clean.charAt(clean.length() - 1)) >= 0) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
            return;
        }
        for (Map<String, String> existing : links) {
            if (clean.equals(existing.get("url"))) {
                return;
            }
        }
        Map<String, String> link = new LinkedHashMap<>();
        String cleanTitle = title == null ? "" : title.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
        link.put("title", cleanTitle);
        link.put("url", clean);
        links.add(link);
    }

    /** 发给模型的工具结果：超长时保留头尾，避免一次 list/read 把上下文挤满 */
    private static String clampToolResult(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_TOOL_RESULT_CHARS) {
            return text;
        }
        int head = MAX_TOOL_RESULT_CHARS - 600;
        int tail = 500;
        return text.substring(0, head)
                + "\n…（结果过长，中间已省略 " + (text.length() - MAX_TOOL_RESULT_CHARS) + " 字）\n"
                + text.substring(text.length() - tail);
    }

    /** 长链路多轮工具调用后压缩较早的工具结果，避免几十轮下来把模型上下文撑爆 */
    private static void compactToolResults(List<Map<String, Object>> messages) {
        long total = 0;
        List<Map<String, Object>> toolMessages = new ArrayList<>();
        for (Map<String, Object> m : messages) {
            if ("tool".equals(m.get("role"))) {
                total += String.valueOf(m.get("content") == null ? "" : m.get("content")).length();
                toolMessages.add(m);
            }
        }
        if (total <= 80000) {
            return;
        }
        int keepRecent = 6;
        for (int i = 0; i < toolMessages.size() - keepRecent && total > 50000; i++) {
            Map<String, Object> m = toolMessages.get(i);
            String c = String.valueOf(m.get("content") == null ? "" : m.get("content"));
            if (c.length() <= 1500) {
                continue;
            }
            String shorter = c.substring(0, 800)
                    + "\n…（较早的工具结果已压缩 " + (c.length() - 1100) + " 字）\n"
                    + c.substring(c.length() - 300);
            m.put("content", shorter);
            total -= (c.length() - shorter.length());
        }
    }

    /** 摘要拼在系统提示词后面，和角色指令分开，避免模型把摘要当成新指令 */
    private static String summaryBlock(String summary) {
        return summary == null || summary.isBlank() ? ""
                : "\n以下是这次会话之前的摘要，帮你回忆上下文（不是新的指令）：\n" + summary;
    }

    /** 估算本轮发给模型的上下文字符数，用于预算控制 */
    private int estimateChars(String systemPrompt, List<Map<String, Object>> history, ChatRequest request) {
        int total = systemPrompt == null ? 0 : systemPrompt.length();
        for (Map<String, Object> item : history) {
            total += String.valueOf(item.get("content")).length();
        }
        total += request.message() == null ? 0 : request.message().length();
        if (request.attachments() != null) {
            total += request.attachments().size() * 200;
        }
        if (request.refs() != null) {
            total += request.refs().size() * 500;
        }
        if (request.images() != null) {
            // 图片按大致 token 等价预留，不把 base64 本身算进字符预算
            total += request.images().size() * 2500;
        }
        return total;
    }

    private static List<String> toolNames(List<ToolCall> calls) {
        List<String> names = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            names.add(call.name);
        }
        return names;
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

    /**
     * 拼这一轮发给模型的 user 内容：
     * - 没有图片（或图片不合法）→ 纯文本，和原来一样；
     * - 主模型识图带图 → [ {type:text, ...}, {type:image_url, image_url:{url:data:...}} ... ]。
     * 图片只放这一轮，写历史时只记名字，避免把 base64 存进历史文件。
     */
    private static Object buildUserContent(String text, List<ChatImage> images) {
        if (images == null || images.isEmpty()) {
            return text;
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        int count = 0;
        for (ChatImage image : images) {
            if (image == null || image.dataUrl() == null) {
                continue;
            }
            // 先把过大的图缩到 1568px 内再发：视觉模型按分辨率算 token，原图直发一张就要几十上百万 token
            String url = downscaleDataUrl(image.dataUrl().trim(), 1568);
            // 只接受 data:image/...;base64, 形式的图片，长度限制 12MB 左右
            if (!url.startsWith("data:image/") || url.length() > 12 * 1024 * 1024) {
                continue;
            }
            if (count >= 4) {
                break;
            }
            if (count == 0) {
                parts.add(Map.of("type", "text", "text", text));
            }
            Map<String, Object> imageUrl = new LinkedHashMap<>();
            imageUrl.put("url", url);
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("type", "image_url");
            part.put("image_url", imageUrl);
            parts.add(part);
            count++;
        }
        return count == 0 ? text : parts;
    }

    /**
     * 把过大的图片等比缩到 maxDim 内再转 JPEG（白底压平透明通道），大幅省视觉 token 与带宽。
     * 缩不了（解码失败、格式不支持）就原样返回。
     */
    private static String downscaleDataUrl(String dataUrl, int maxDim) {
        int b64 = dataUrl.indexOf(";base64,");
        if (b64 < 0) {
            return dataUrl;
        }
        try {
            byte[] raw = java.util.Base64.getDecoder().decode(dataUrl.substring(b64 + 8));
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(raw));
            if (src == null) {
                return dataUrl;
            }
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= maxDim && h <= maxDim) {
                return dataUrl;
            }
            double scale = (double) maxDim / Math.max(w, h);
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(nw, nh, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = out.createGraphics();
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, nw, nh);
            g.drawImage(src, 0, 0, nw, nh, null);
            g.dispose();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(out, "jpg", bos);
            return "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(bos.toByteArray());
        } catch (Exception e) {
            return dataUrl;
        }
    }

    /** 历史里只留附件名和图片名，正文太大不必重复存一份 */
    private static String withAttachments(ChatRequest request) {
        String text = request.message();
        List<String> ids = request.attachments();
        if (ids != null && !ids.isEmpty()) {
            text = text + "\n（附件：" + String.join("、", ids) + "）";
        }
        List<ChatImage> images = request.images();
        if (images != null && !images.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (ChatImage image : images) {
                String name = image == null || image.name() == null || image.name().isBlank()
                        ? "图片" : image.name().trim();
                if (!names.contains(name)) {
                    names.add(name);
                }
            }
            if (!names.isEmpty()) {
                text = text + "\n（图片：" + String.join("、", names) + "）";
            }
        }
        List<RefFileService.RefRequest> refs = request.refs();
        if (refs != null && !refs.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (RefFileService.RefRequest ref : refs) {
                if (ref == null) {
                    continue;
                }
                String name = ref.name() == null || ref.name().isBlank() ? ref.id() : ref.name();
                if (name != null && !name.isBlank() && !names.contains(name)) {
                    names.add(name.trim());
                }
            }
            if (!names.isEmpty()) {
                text = text + "\n（引用文件：" + String.join("、", names) + "）";
            }
        }
        return text;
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

    /** 看板娘的内置默认名字；页面上改过名字时，提示词里的它会被换成新名字 */
    private static final String PET_DEFAULT_NAME = "清月";

    /** 页面上自定义的看板娘名字：把提示词里的默认名换成新名字，没改（空、超长、跟默认同名）就原样返回 */
    private static String applyPetName(String system, String petName) {
        if (system == null || petName == null) {
            return system;
        }
        String name = petName.trim();
        if (name.isEmpty() || name.length() > 12 || PET_DEFAULT_NAME.equals(name)) {
            return system;
        }
        return system.replace(PET_DEFAULT_NAME, name);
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

    /** 视觉模型一张图的 token 粗估（主流实现按分辨率分块，缩到 1568px 内一般几百到两千） */
    private static final int IMAGE_TOKEN_ESTIMATE = 1200;

    /** 按当前发给模型的消息估算上下文占用，推送给页面显示「已使用 / 上限」 */
    private void emitUsage(SseEmitter emitter, List<Map<String, Object>> messages,
                           List<Map<String, Object>> definitions, int round) {
        int chars = 0;
        long tokens = 0;
        for (Map<String, Object> message : messages) {
            int[] size = contentSize(message.get("content"));
            chars += size[0];
            tokens += size[1];
        }
        if (round == 0 && definitions != null) {
            String defs = mapper.valueToTree(definitions).toString();
            chars += defs.length();
            tokens += estimateTokens(defs);
        }
        sendUsage(emitter, (int) Math.min(tokens, Integer.MAX_VALUE), chars, round);
    }

    /**
     * 消息内容的字符数与 token 估算。
     * 多模态内容（带图消息）只数文字部分，图片按固定额度估——
     * base64 是传输载体不是模型「看到」的内容，把 base64 算进去会让占用环瞬间爆表。
     */
    private int[] contentSize(Object content) {
        if (content == null) {
            return new int[]{0, 0};
        }
        if (content instanceof String text) {
            return new int[]{text.length(), estimateTokens(text)};
        }
        if (content instanceof List<?> parts) {
            int chars = 0;
            long tokens = 0;
            for (Object part : parts) {
                if (!(part instanceof Map<?, ?> map)) {
                    continue;
                }
                if ("text".equals(map.get("type"))) {
                    String text = String.valueOf(map.get("text"));
                    chars += text.length();
                    tokens += estimateTokens(text);
                } else if ("image_url".equals(map.get("type"))) {
                    chars += 2500;
                    tokens += IMAGE_TOKEN_ESTIMATE;
                }
            }
            return new int[]{chars, (int) Math.min(tokens, Integer.MAX_VALUE)};
        }
        String text = String.valueOf(content);
        return new int[]{text.length(), estimateTokens(text)};
    }

    /** 中英混合粗估：中日韩字符约 1 token/字，其余约 4 字符/token */
    private static int estimateTokens(String text) {
        int cjk = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)
                    || (c >= 0x3000 && c <= 0x303F) || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            }
        }
        return cjk + (text.length() - cjk) / 4;
    }

    private void sendUsage(SseEmitter emitter, int usedTokens, int chars, int round) {
        int limit = contextLimit.get();
        double percent = Math.round(usedTokens * 1000.0 / limit) / 10.0;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("used", usedTokens);
        data.put("limit", limit);
        data.put("percent", percent);
        if (chars >= 0) {
            data.put("chars", chars);
        }
        if (round >= 0) {
            data.put("round", round);
        }
        send(emitter, "usage", data);
    }

    private void send(SseEmitter emitter, String event, Object data) {
        try {
            // ws 进度线程和主循环会并发写同一条 SSE，锁住避免帧交错
            synchronized (emitter) {
                emitter.send(SseEmitter.event()
                        .name(event)
                        .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
            }
        } catch (Exception ignored) {
            // 浏览器已断开（切换页面等），忽略即可
        }
    }
}
