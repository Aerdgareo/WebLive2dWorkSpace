package com.example.ai_pet_demo.util;

/**
 * 把模型调用抛出的异常翻译成能给用户看的一句话。
 * 对话流和定时任务本来各写了一份，这里统一放一处，文案改动只改这里。
 */
public final class ModelErrors {

    public static final String TIMEOUT = "模型响应超时，请稍后再试";

    private ModelErrors() {
    }

    public static boolean isTimeout(Throwable e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof java.net.http.HttpTimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (message.contains("timed out") || message.contains("Timeout"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** 超时统一文案，其它异常保留原始原因 */
    public static String reason(Throwable e) {
        if (isTimeout(e)) {
            return TIMEOUT;
        }
        String message = e == null ? "" : e.getMessage();
        return message == null || message.isBlank() ? String.valueOf(e) : message;
    }
}
