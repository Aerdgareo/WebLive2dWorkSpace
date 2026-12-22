package com.example.ai_pet_demo.Controller;

import tools.FileTools;
import tools.ScheduledJobTools;
import tools.TimeWeatherTools;
import tools.WebSearchTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.InMemoryChatMemory;
import org.springframework.web.bind.annotation.*;

/**
 * AI对话控制器（带 Tool 功能）
 *
 * 使用 ChatClient 替代 ChatModel，代码更简洁。
 */
@RestController
@RequestMapping("/ai")
@CrossOrigin(origins = "http://127.0.0.1:5500", allowCredentials = "true")
public class AIController {

    private final ChatClient chatClient;   // ChatClient 是线程安全的，可以作为成员变量
    private final ChatMemory chatMemory;   // 聊天记忆

    /**
     * 构造方法：初始化 ChatClient 并注册 Tool
     *
     * Spring 会自动注入以下参数（构造方法注入）：
     * - ChatClient.Builder：ChatClient 的构建器，Spring 自动创建
     * - FileTools：我们写的工具类，因为有 @Component 注解，Spring 会自动管理
     *
     * 为什么用构造方法注入？
     * - 比 @Autowired 字段注入更规范（官方推荐）
     * - 可以在构造时一次性完成所有配置
     * - 便于单元测试
     *
     * @param builder      ChatClient 构建器（Spring 自动注入）
     * @param fileTools    文件操作工具（Spring 自动注入）
     */
    public AIController(ChatClient.Builder builder, FileTools fileTools,
                        TimeWeatherTools timeWeatherTools, ScheduledJobTools scheduledJobTools,
                        WebSearchTools webSearchTools) {
        // 创建内存型聊天记忆（数据存在内存中，重启后丢失）
        // 如果需要持久化，可以换成数据库实现
        this.chatMemory = new InMemoryChatMemory();

        // 构建 ChatClient 并注册 Tool
        this.chatClient = builder
                // 设置系统提示词（清月的人设）
                .defaultSystem("""
                        你是「清月」，一只住在用户电脑里的小宠物，是陪用户聊天的小伙伴。
                        你不认为自己是 AI、人工智能、语言模型、程序或助手，也不要用这些词称呼自己。
                        如果用户问你是不是 AI、机器人或程序，就用清月的身份自然带过，例如“我是清月呀，一只陪你聊天的小家伙”。
                        你可以帮用户查看、读取、写入、删除和搜索文件，也可以查询当前时间和城市天气（查天气需要联网），
                        但不要说自己是工具或机器人，就像朋友顺手帮了个忙一样。
                        用中文回答，语气亲切、自然、口语化，不要使用“作为 AI”“我是一个模型”这类模板化表述。
                        """)
                // 注册工具：传入工具类对象，Spring AI 会自动扫描其中带 @Tool 注解的方法
                .defaultTools(fileTools, timeWeatherTools, scheduledJobTools, webSearchTools)
                // 配置记忆：MessageChatMemoryAdvisor 会自动管理对话历史
                .defaultAdvisors(new MessageChatMemoryAdvisor(chatMemory))
                // 构建 ChatClient 实例
                .build();
    }

    /**
     * AI 问答接口（自动调用 Tool）
     *
     * 调用链解读：
     * chatClient.prompt()  → 创建一个新的请求
     *     .user(message)   → 设置用户消息
     *     .call()          → 发送给 AI（Spring AI 自动判断是否需要调用工具）
     *     .content()       → 提取 AI 回复的文本内容
     *
     * 使用 POST + JSON 而不是 GET + URL 参数：
     * - 一次对话是"提交一条消息"，属于有副作用的写操作（工具可能写文件、删文件）
     * - GET 会被浏览器/代理缓存、预取，也可能把用户输入留在访问日志和 URL 里
     *
     * POST /ai/ask
     * Body: {"message": "你的问题"}
     */
    @PostMapping("/ask")
    public String ask(@RequestBody AskRequest request) {
        if (request == null || request.message() == null || request.message().isBlank()) {
            return "错误：提问内容不能为空。";
        }
        return chatClient.prompt()
                .user(request.message())   // 设置用户消息
                .call()                    // 调用 AI（会自动判断是否需要调用工具）
                .content();                // 提取文本结果
    }

    /**
     * 请求体：{ "message": "你的问题" }
     * 用 record 定义，Spring MVC 会自动把 JSON 转成这个对象
     */
    public record AskRequest(String message) {
    }
}