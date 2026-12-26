package com.example.ai_pet_demo.Service;

import com.example.ai_pet_demo.util.ModelErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 定时任务：到点自动向模型发起一轮对话，把结果推给页面。
 *
 * 存储：任务写在用户目录的 .qingyue/jobs.json，后端重启后还在；
 * 执行结果只放在内存里，页面用 /ai/jobs/events?since= 增量取。
 */
@Service
public class ScheduledJobService {

    /** 推给页面的一条执行结果 */
    public record JobEvent(String id, String jobId, String title, String mode,
                           String text, boolean error, long time) {
    }

    private record JobSnapshot(String id, String title, String prompt, String mode) {
    }

    private static final Logger log = LoggerFactory.getLogger(ScheduledJobService.class);
    private static final int MAX_EVENTS = 50;
    private static final int MAX_JOBS = 20;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private static final String JOB_PROMPT = """
            你是「清月」，正在替用户执行他自己设置的一条定时任务。
            直接给出这次任务的结果，不要寒暄，也不要解释这是一条定时任务或提醒。
            用中文，条理清楚；能分点就分点，不要使用 Markdown 的星号、# 等符号，用「1. 2. 3.」即可。
            拿不准的信息不要编造，简短说明即可。
            """;

    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final HttpClient http;

    private final ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "ai-scheduled-job");
        thread.setDaemon(true);
        return thread;
    });

    /** 同一任务不并发执行 */
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    /** 正在执行的任务对应的 Future，取消后台任务时拿来打断请求 */
    private final Map<String, Future<?>> runningFutures = new ConcurrentHashMap<>();
    /** 后台任务登记处：每次执行登记成一条后台任务，页面据此显示「N 个后台任务运行中」 */
    private final BackgroundTaskService taskService;

    /** 任务按创建顺序保存，所有读写都在 synchronized(this) 里 */
    private final Map<String, ScheduledJob> jobs = new LinkedHashMap<>();
    private final LinkedList<JobEvent> events = new LinkedList<>();
    private final Path storeFile;
    private final ModelConfigService modelConfig;
    private final int maxTokens;

    public ScheduledJobService(ModelConfigService modelConfig,
                               BackgroundTaskService taskService,
                               @Value("${ai.max-tokens:8192}") int maxTokens,
                               @Value("${ai.jobs.file:}") String storeFileConfig,
                               HttpClient http) {
        this.modelConfig = modelConfig;
        this.taskService = taskService;
        this.maxTokens = maxTokens;
        this.http = http;

        String path = storeFileConfig == null || storeFileConfig.isBlank()
                ? Path.of(System.getProperty("user.home"), ".qingyue", "jobs.json").toString()
                : storeFileConfig;
        this.storeFile = Path.of(path).toAbsolutePath().normalize();
        load();
    }

    // ==================== 对外接口 ====================

    public synchronized List<ScheduledJob> list() {
        return new ArrayList<>(jobs.values());
    }

    public synchronized ScheduledJob create(Map<String, Object> body) {
        String prompt = text(body.get("prompt"));
        if (prompt.isBlank()) {
            throw new IllegalArgumentException("任务内容不能为空");
        }
        if (jobs.size() >= MAX_JOBS) {
            throw new IllegalStateException("定时任务最多 " + MAX_JOBS + " 个，先删掉不用的");
        }

        ScheduledJob job = new ScheduledJob();
        job.setId(UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        String title = text(body.get("title"));
        job.setTitle(title.isBlank() ? shorten(prompt) : title);
        job.setPrompt(prompt);
        job.setMode("pet".equals(text(body.get("mode"))) ? "pet" : "work");
        job.setSchedule("daily".equals(text(body.get("schedule"))) ? "daily" : "interval");
        job.setIntervalMinutes(clamp(number(body.get("intervalMinutes"), 60), 1, 1440));
        job.setDailyTime(normalizeTime(text(body.get("dailyTime"))));
        job.setEnabled(true);
        job.setNextRunAt(nextRunAt(job, System.currentTimeMillis()));

        jobs.put(job.getId(), job);
        save();
        return job;
    }

    public synchronized ScheduledJob toggle(String id) {
        ScheduledJob job = require(id);
        job.setEnabled(!job.isEnabled());
        // 重新启用时重新排下一次，避免补跑一堆过期任务
        job.setNextRunAt(job.isEnabled() ? nextRunAt(job, System.currentTimeMillis()) : 0L);
        save();
        return job;
    }

    public synchronized void delete(String id) {
        if (jobs.remove(id) != null) {
            save();
        }
    }

    /** 手动立刻跑一次 */
    public synchronized void runNow(String id) {
        ScheduledJob job = require(id);
        runJob(snapshot(job));
    }

    public synchronized List<JobEvent> eventsSince(long since) {
        List<JobEvent> result = new ArrayList<>();
        for (JobEvent event : events) {
            if (event.time() > since) {
                result.add(event);
            }
        }
        return result;
    }

    public long now() {
        return System.currentTimeMillis();
    }

    // ==================== 调度 ====================

    /** 每 15 秒扫一次有没有到点的任务；服务在跑才会触发 */
    @Scheduled(fixedDelay = 15000, initialDelay = 10000)
    public void tick() {
        long now = System.currentTimeMillis();
        List<JobSnapshot> due = new ArrayList<>();
        synchronized (this) {
            boolean dirty = false;
            for (ScheduledJob job : jobs.values()) {
                if (!job.isEnabled()) {
                    continue;
                }
                if (job.getNextRunAt() <= 0) {
                    job.setNextRunAt(nextRunAt(job, now));
                    dirty = true;
                    continue;
                }
                if (job.getNextRunAt() <= now) {
                    job.setNextRunAt(nextRunAt(job, now));
                    due.add(snapshot(job));
                    dirty = true;
                }
            }
            if (dirty) {
                save();
            }
        }
        for (JobSnapshot job : due) {
            runJob(job);
        }
    }

    private void runJob(JobSnapshot job) {
        if (!running.add(job.id())) {
            return;
        }
        // 每次执行都登记成一条后台任务，页面据此显示「N 个后台任务运行中」并可取消
        String taskId = taskService.start("job", job.title(), job.prompt(), job.mode(), job.id(), true, () -> {
            Future<?> future = runningFutures.get(job.id());
            if (future != null) {
                future.cancel(true);
            }
        });
        // 记下本次执行的 Future，收尾时只清理属于自己的那一条，避免误删紧接着启动的新一轮
        Future<?>[] selfRef = new Future<?>[1];
        Future<?> future = executor.submit(() -> {
            try {
                if (taskService.isCancelled(taskId)) {
                    return;
                }
                String answer;
                try {
                    answer = askModel(job);
                } catch (Exception e) {
                    if (taskService.isCancelled(taskId)) {
                        return;
                    }
                    String message = friendly(e);
                    log.warn("定时任务 {} 执行失败：{}", job.title(), message);
                    taskService.fail(taskId, message);
                    synchronized (this) {
                        ScheduledJob stored = jobs.get(job.id());
                        if (stored != null) {
                            stored.setLastRunAt(System.currentTimeMillis());
                            stored.setLastError(message);
                            save();
                        }
                        pushEvent(job.id(), job.title(), job.mode(), message, true);
                    }
                    return;
                }
                if (taskService.isCancelled(taskId)) {
                    return;
                }
                taskService.finish(taskId, answer);

                synchronized (this) {
                    ScheduledJob stored = jobs.get(job.id());
                    if (stored != null) {
                        stored.setLastRunAt(System.currentTimeMillis());
                        stored.setLastResult(answer);
                        stored.setLastError(null);
                        save();
                    }
                    pushEvent(job.id(), job.title(), job.mode(), answer, false);
                }
            } catch (Throwable t) {
                // 兜底：别让异常把任务永远留在「运行中」
                log.warn("定时任务 {} 执行异常：{}", job.title(), t.getMessage());
                taskService.fail(taskId, "执行异常");
            } finally {
                Future<?> self = selfRef[0];
                Future<?> current = runningFutures.get(job.id());
                if (current == null || current == self) {
                    runningFutures.remove(job.id());
                    running.remove(job.id());
                }
            }
        });
        selfRef[0] = future;
        runningFutures.put(job.id(), future);
        // 取消可能发生在 Future 放进 map 之前：补一刀，并清掉运行标记
        if (taskService.isCancelled(taskId) || future.isDone()) {
            future.cancel(true);
            if (runningFutures.get(job.id()) == future) {
                runningFutures.remove(job.id());
                running.remove(job.id());
            }
        }
    }

    /** 非流式调用模型；定时任务不需要逐字，拿完整结果就行 */
    private String askModel(JobSnapshot job) throws Exception {
        ModelConfigService.Provider provider = modelConfig.chat();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", provider.model());
        payload.put("stream", false);
        payload.put("max_tokens", maxTokens);
        payload.put("reasoning_effort", "pet".equals(job.mode()) ? "low" : "high");
        payload.put("messages", List.of(
                Map.of("role", "system", "content", JOB_PROMPT),
                Map.of("role", "user", "content", job.prompt())
        ));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(provider.endpoint()))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Authorization", "Bearer " + provider.apiKey())
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = http.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            throw new IllegalStateException("模型服务返回 " + response.statusCode());
        }
        JsonNode root = mapper.readTree(response.body());
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        if (content.isBlank()) {
            throw new IllegalStateException("模型没有返回内容");
        }
        return content.trim();
    }

    // ==================== 存取 ====================

    private void pushEvent(String jobId, String title, String mode, String text, boolean error) {
        events.addLast(new JobEvent(
                UUID.randomUUID().toString().replace("-", "").substring(0, 8),
                jobId, title, mode, text, error, System.currentTimeMillis()));
        while (events.size() > MAX_EVENTS) {
            events.removeFirst();
        }
    }

    private void load() {
        if (!Files.isRegularFile(storeFile)) {
            return;
        }
        try {
            List<ScheduledJob> saved = mapper.readValue(Files.readString(storeFile, StandardCharsets.UTF_8),
                    mapper.getTypeFactory().constructCollectionType(List.class, ScheduledJob.class));
            long now = System.currentTimeMillis();
            for (ScheduledJob job : saved) {
                if (job.getId() == null || job.getId().isBlank()) {
                    continue;
                }
                // 关机期间错过的执行不补跑，重新排下一次
                if (job.isEnabled() && job.getNextRunAt() <= now) {
                    job.setNextRunAt(nextRunAt(job, now));
                }
                jobs.put(job.getId(), job);
            }
            log.info("已加载 {} 个定时任务（{}）", jobs.size(), storeFile);
        } catch (Exception e) {
            log.warn("定时任务文件读取失败：{}", e.getMessage());
        }
    }

    private void save() {
        try {
            Path parent = storeFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(storeFile, mapper.writeValueAsString(new ArrayList<>(jobs.values())),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("定时任务保存失败：{}", e.getMessage());
        }
    }

    // ==================== 小工具 ====================

    private ScheduledJob require(String id) {
        ScheduledJob job = jobs.get(id);
        if (job == null) {
            throw new IllegalArgumentException("任务不存在");
        }
        return job;
    }

    private static JobSnapshot snapshot(ScheduledJob job) {
        return new JobSnapshot(job.getId(), job.getTitle(), job.getPrompt(), job.getMode());
    }

    /** 按任务配置算出下一次执行的毫秒时间戳 */
    private static long nextRunAt(ScheduledJob job, long from) {
        if ("daily".equals(job.getSchedule())) {
            LocalTime target = LocalTime.parse(normalizeTime(job.getDailyTime()), TIME_FORMAT);
            LocalDateTime now = LocalDateTime.ofInstant(Instant.ofEpochMilli(from), ZoneId.systemDefault());
            LocalDateTime at = now.toLocalDate().atTime(target);
            if (!at.isAfter(now)) {
                at = at.plusDays(1);
            }
            return at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        }
        int minutes = clamp(job.getIntervalMinutes(), 1, 1440);
        return from + minutes * 60_000L;
    }

    private static String normalizeTime(String value) {
        if (value == null || !value.matches("\\d{1,2}:\\d{2}")) {
            return "09:00";
        }
        String[] parts = value.split(":");
        int hour = clamp(Integer.parseInt(parts[0]), 0, 23);
        int minute = clamp(Integer.parseInt(parts[1]), 0, 59);
        return String.format("%02d:%02d", hour, minute);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String shorten(String text) {
        String single = text.replaceAll("\\s+", " ").trim();
        return single.length() <= 16 ? single : single.substring(0, 16) + "…";
    }

    private static String friendly(Exception e) {
        return ModelErrors.reason(e);
    }
}
