package com.melonhu.indexrecord.diagnostics;

/**
 * Hook 进程侧的采集计数。
 *
 * 为什么要在宿主进程里数：应用侧只能看到「已经跨进程送过来的 payload」，
 * 「Hook 看见了目标请求但没有交出去」这一段在应用进程里是完全不可见的。
 * 少了这一段，用户报告「抓不到」时就无法区分是 Hook 没生效还是解析失败。
 *
 * 这个类刻意只依赖 java.*，因此可以在纯 JVM 上直接跑测试，
 * 不必为了验证几个计数去装 Android SDK。
 */
public final class HookCounters {

    private long hits;
    private long enqueued;
    private long rejectedContentType;
    private long rejectedEmptyBody;
    private long enqueueFailures;
    private long lastFlushAt;

    /** Hook 命中了白名单里的 URL，还没看内容类型。 */
    public synchronized void onHit() {
        hits++;
    }

    /** 内容类型不是 JSON/文本，直接放弃。 */
    public synchronized void onRejectedContentType() {
        rejectedContentType++;
    }

    /** 响应体为空或 peek 失败。 */
    public synchronized void onRejectedEmptyBody() {
        rejectedEmptyBody++;
    }

    /** 落盘结果：true 表示已进队列，false 表示写盘失败。 */
    public synchronized void onEnqueue(boolean success) {
        if (success) {
            enqueued++;
        } else {
            enqueueFailures++;
        }
    }

    public synchronized boolean hasData() {
        return hits > 0 || enqueued > 0 || rejectedContentType > 0 ||
            rejectedEmptyBody > 0 || enqueueFailures > 0;
    }

    /**
     * 到点回传。除了按间隔，时钟回拨也要允许回传，
     * 否则一次系统时间调整会让计数器永久卡住。
     */
    public synchronized boolean shouldFlush(long now, long intervalMs) {
        if (!hasData()) return false;
        if (lastFlushAt <= 0) return true;
        if (now < lastFlushAt) return true;
        return now - lastFlushAt >= intervalMs;
    }

    /**
     * 取走当前计数并清零。回传失败会丢掉这一帧，这是有意的取舍：
     * 计数是近似指标，保留旧值会让后续帧重复计算，反而更失真。
     */
    public synchronized String drainJson(long now, String hostApp) {
        StringBuilder out = new StringBuilder(160);
        out.append("{\"v\":1,\"k\":\"frame\",\"t\":").append(now)
            .append(",\"h\":").append(quote(hostApp))
            .append(",\"c\":{\"hit\":").append(hits)
            .append(",\"enq\":").append(enqueued)
            .append(",\"ct\":").append(rejectedContentType)
            .append(",\"emp\":").append(rejectedEmptyBody)
            .append(",\"fail\":").append(enqueueFailures)
            .append("}}");
        hits = 0;
        enqueued = 0;
        rejectedContentType = 0;
        rejectedEmptyBody = 0;
        enqueueFailures = 0;
        lastFlushAt = now;
        return out.toString();
    }

    private static String quote(String value) {
        if (value == null || value.isEmpty()) return "\"\"";
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        out.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int pad = hex.length(); pad < 4; pad++) out.append('0');
                        out.append(hex);
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
        return out.toString();
    }
}
