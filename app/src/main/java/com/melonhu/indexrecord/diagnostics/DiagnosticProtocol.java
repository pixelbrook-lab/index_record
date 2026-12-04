package com.melonhu.indexrecord.diagnostics;

/**
 * 诊断帧在既有跨进程通道上的寻址约定。
 *
 * 复用一个保留 URL 前缀而不是新增 Binder 事务号：宿主进程里的 hook 代码
 * 和应用进程里的桥接代码各自升级节奏不同，改协议会带来版本错配，
 * 而「URL 前缀 + 一段 JSON」这种形态新旧版本都能忽略。
 */
public final class DiagnosticProtocol {

    public static final String URL_PREFIX = "index-record-diag://";
    /** 采集漏斗计数帧。 */
    public static final String URL_FUNNEL = URL_PREFIX + "funnel";

    private DiagnosticProtocol() {}

    public static boolean isDiagnosticUrl(String url) {
        return url != null && url.regionMatches(true, 0, URL_PREFIX, 0, URL_PREFIX.length());
    }
}
