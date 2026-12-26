package com.example.ai_pet_demo.Service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 后台任务登记处：脱离当前对话窗口的长任务（定时任务执行等）都在这里登记。
 * 页面上的「N 个后台任务运行中」提示条、顶栏角标和后台任务面板都读这份快照。
 *
 * 只放内存：任务体本身是活的，后端重启后定时任务会重新排期，没必要把旧记录落盘。
 */
@Service
public class BackgroundTaskService {

    private static final int MAX_RECENT = 12;
    private static final int MAX_RESULT_CHARS = 1500;

    private static final class Task {
        String id;
        String kind;
        String title;
        String detail;
        String mode;
        String sourceId;
        boolean cancellable;
        long startedAt;
        volatile String status;
        volatile long finishedAt;
        volatile String result;
        volatile String error;
    }

    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private final Map<String, Runnable> cancelHooks = new LinkedHashMap<>();

    /**
     * 登记一条正在运行的后台任务。
     *
     * @param kind      任务类型：job（定时任务）/ chat（后台对话，由页面自己维护）
     * @param onCancel  取消时的回调，可为 null
     * @return 任务 id
     */
    public synchronized String start(String kind, String title, String detail, String mode,
                                     String sourceId, boolean cancellable, Runnable onCancel) {
        Task task = new Task();
        task.id = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        task.kind = kind == null || kind.isBlank() ? "task" : kind.trim();
        task.title = title == null || title.isBlank() ? "后台任务" : title.trim();
        task.detail = detail == null ? "" : detail.trim();
        task.mode = "pet".equals(mode) ? "pet" : "work";
        task.sourceId = sourceId == null ? "" : sourceId;
        task.cancellable = cancellable;
        task.startedAt = System.currentTimeMillis();
        task.status = "running";
        tasks.put(task.id, task);
        if (onCancel != null) {
            cancelHooks.put(task.id, onCancel);
        }
        return task.id;
    }

    /** 正常结束：只有还在运行的任务才会被改成 done，已取消/已结束的不覆盖 */
    public void finish(String id, String result) {
        complete(id, "done", result, null);
    }

    /** 执行失败 */
    public void fail(String id, String error) {
        complete(id, "failed", null, error == null || error.isBlank() ? "执行失败" : error.trim());
    }

    private synchronized void complete(String id, String status, String result, String error) {
        Task task = tasks.get(id);
        if (task == null || !"running".equals(task.status)) {
            return;
        }
        cancelHooks.remove(id);
        task.status = status;
        task.finishedAt = System.currentTimeMillis();
        if (result != null) {
            task.result = clamp(result);
        }
        if (error != null) {
            task.error = clamp(error);
        }
        prune();
    }

    /** 取消一条正在运行的任务；任务不存在或已经结束时返回 false */
    public boolean cancel(String id) {
        Runnable hook;
        synchronized (this) {
            Task task = tasks.get(id);
            if (task == null || !"running".equals(task.status)) {
                return false;
            }
            task.status = "cancelled";
            task.finishedAt = System.currentTimeMillis();
            task.error = "已取消";
            hook = cancelHooks.remove(id);
            prune();
        }
        if (hook != null) {
            try {
                hook.run();
            } catch (Exception ignored) {
                // 取消失败由执行线程自己收尾，这里不影响接口返回
            }
        }
        return true;
    }

    /** 这条任务是否已经被取消（执行线程用来决定还要不要写回结果） */
    public synchronized boolean isCancelled(String id) {
        Task task = tasks.get(id);
        return task != null && "cancelled".equals(task.status);
    }

    /** 从「最近完成」里移除一条记录（运行中的任务不能直接移除） */
    public synchronized void dismiss(String id) {
        Task task = tasks.get(id);
        if (task != null && !"running".equals(task.status)) {
            tasks.remove(id);
            cancelHooks.remove(id);
        }
    }

    /** 给页面轮询用的快照：运行中的任务 + 最近结束的任务 */
    public synchronized Map<String, Object> snapshot() {
        List<Map<String, Object>> running = new ArrayList<>();
        List<Map<String, Object>> recent = new ArrayList<>();
        List<Task> finished = new ArrayList<>();
        for (Task task : tasks.values()) {
            if ("running".equals(task.status)) {
                running.add(toMap(task));
            } else {
                finished.add(task);
            }
        }
        for (int i = finished.size() - 1; i >= 0 && recent.size() < MAX_RECENT; i--) {
            recent.add(toMap(finished.get(i)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("now", System.currentTimeMillis());
        out.put("runningCount", running.size());
        out.put("running", running);
        out.put("recent", recent);
        return out;
    }

    private Map<String, Object> toMap(Task task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", task.id);
        map.put("kind", task.kind);
        map.put("title", task.title);
        map.put("detail", task.detail);
        map.put("mode", task.mode);
        map.put("sourceId", task.sourceId);
        map.put("cancellable", task.cancellable);
        map.put("status", task.status);
        map.put("startedAt", task.startedAt);
        map.put("finishedAt", task.finishedAt);
        map.put("result", task.result == null ? "" : task.result);
        map.put("error", task.error == null ? "" : task.error);
        return map;
    }

    /** 只保留最近 MAX_RECENT 条已结束任务，避免内存越攒越多 */
    private void prune() {
        List<String> finishedIds = new ArrayList<>();
        for (Task task : tasks.values()) {
            if (!"running".equals(task.status)) {
                finishedIds.add(task.id);
            }
        }
        int remove = finishedIds.size() - MAX_RECENT;
        for (int i = 0; i < remove; i++) {
            tasks.remove(finishedIds.get(i));
        }
        cancelHooks.keySet().removeIf(id -> !tasks.containsKey(id));
    }

    private static String clamp(String text) {
        String trimmed = text.trim();
        return trimmed.length() <= MAX_RESULT_CHARS ? trimmed : trimmed.substring(0, MAX_RESULT_CHARS) + "…";
    }
}
