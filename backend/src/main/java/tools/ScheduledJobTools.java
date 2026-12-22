package tools;

import com.example.ai_pet_demo.Service.ScheduledJob;
import com.example.ai_pet_demo.Service.ScheduledJobService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时任务工具：让清月在对话里直接建任务、看任务、删任务。
 *
 * 参数全部用 String：对话接口按字符串把参数回填给工具方法，
 * 数字和时间由这里自己解析，模型少填一个也不会出错。
 */
@Component
public class ScheduledJobTools {

    private static final DateTimeFormatter NEXT_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private final ScheduledJobService jobs;

    public ScheduledJobTools(ScheduledJobService jobs) {
        this.jobs = jobs;
    }

    @Tool(description = "创建定时任务：到点后自动替用户执行一件事，结果会出现在对话里。"
            + "用户说「每天…」「每隔…」「到点提醒我…」时调用")
    public String createScheduledJob(
            @ToolParam(description = "到点后要做的事，一句话写清楚，例如：提醒我今天要做的事，并列出三条最要紧的") String prompt,
            @ToolParam(description = "任务名称，简短几个字，例如：早间待办；留空则自动截取任务内容", required = false) String title,
            @ToolParam(description = "重复方式：daily 表示每天固定时刻，interval 表示每隔一段时间；默认 daily", required = false) String repeat,
            @ToolParam(description = "每天执行的时刻，24 小时制 HH:mm，例如 09:00；repeat=daily 时使用", required = false) String dailyTime,
            @ToolParam(description = "间隔多少分钟执行一次，1 到 1440 之间；repeat=interval 时使用", required = false) String intervalMinutes,
            @ToolParam(description = "结果放在哪个对话：work 工作对话（默认），pet 和清月聊天", required = false) String mode
    ) {
        if (prompt == null || prompt.isBlank()) {
            return "创建失败：要说清楚到点后做什么。";
        }

        boolean daily = !isInterval(repeat, dailyTime);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title == null ? "" : title);
        body.put("prompt", prompt);
        body.put("mode", mode == null ? "" : mode);
        body.put("schedule", daily ? "daily" : "interval");
        body.put("dailyTime", dailyTime == null ? "" : dailyTime);
        body.put("intervalMinutes", intervalMinutes == null ? "" : intervalMinutes);

        try {
            ScheduledJob job = jobs.create(body);
            return "已创建定时任务「" + job.getTitle() + "」：" + describe(job)
                    + "，下次执行 " + formatTime(job.getNextRunAt()) + "。";
        } catch (Exception e) {
            return "创建失败：" + e.getMessage();
        }
    }

    @Tool(description = "查看已有的定时任务，返回任务编号、执行方式和内容")
    public String listScheduledJobs() {
        List<ScheduledJob> list = jobs.list();
        if (list.isEmpty()) {
            return "现在还没有定时任务。";
        }
        StringBuilder sb = new StringBuilder("共有 " + list.size() + " 个定时任务：\n");
        for (ScheduledJob job : list) {
            sb.append("  ").append(job.getId()).append("  ").append(job.getTitle())
                    .append("｜").append(describe(job))
                    .append("｜").append(job.isEnabled() ? "已启用" : "已暂停");
            if (job.isEnabled()) {
                sb.append("｜下次 ").append(formatTime(job.getNextRunAt()));
            }
            sb.append("\n      内容：").append(job.getPrompt()).append("\n");
        }
        return sb.toString();
    }

    @Tool(description = "删除定时任务，可以传任务编号，也可以传任务名称里的关键字")
    public String deleteScheduledJob(
            @ToolParam(description = "任务编号（例如 a1b2c3d4）或任务名称里的关键字") String key
    ) {
        String target = key == null ? "" : key.trim();
        if (target.isEmpty()) {
            return "删除失败：要说明删哪个任务。";
        }

        List<ScheduledJob> list = jobs.list();
        for (ScheduledJob job : list) {
            if (job.getId().equalsIgnoreCase(target)) {
                jobs.delete(job.getId());
                return "已删除定时任务「" + job.getTitle() + "」。";
            }
        }

        String needle = target.toLowerCase();
        List<ScheduledJob> matched = new ArrayList<>();
        for (ScheduledJob job : list) {
            String title = job.getTitle() == null ? "" : job.getTitle().toLowerCase();
            String prompt = job.getPrompt() == null ? "" : job.getPrompt().toLowerCase();
            if (title.contains(needle) || prompt.contains(needle)) {
                matched.add(job);
            }
        }
        if (matched.isEmpty()) {
            return "没有找到叫「" + target + "」的定时任务。";
        }
        if (matched.size() > 1) {
            StringBuilder sb = new StringBuilder("找到多个相关任务，说清要删哪个（用编号）：\n");
            for (ScheduledJob job : matched) {
                sb.append("  ").append(job.getId()).append("  ").append(job.getTitle()).append("\n");
            }
            return sb.toString();
        }
        jobs.delete(matched.get(0).getId());
        return "已删除定时任务「" + matched.get(0).getTitle() + "」。";
    }

    // ==================== 小工具 ====================

    /** repeat 或时间像个间隔，就走「每隔一段时间」；否则默认每天 */
    private static boolean isInterval(String repeat, String dailyTime) {
        String value = repeat == null ? "" : repeat.toLowerCase();
        if (value.contains("interval") || value.contains("每隔") || value.contains("间隔")) {
            return true;
        }
        if (value.contains("daily") || value.contains("每天") || value.contains("每日")) {
            return false;
        }
        // 没明确说时：给了时刻就按每天，否则按间隔
        return dailyTime == null || dailyTime.isBlank();
    }

    private static String describe(ScheduledJob job) {
        if ("daily".equals(job.getSchedule())) {
            return "每天 " + job.getDailyTime() + " 执行";
        }
        return "每隔 " + job.getIntervalMinutes() + " 分钟执行";
    }

    private static String formatTime(long millis) {
        return NEXT_FORMAT.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }
}
