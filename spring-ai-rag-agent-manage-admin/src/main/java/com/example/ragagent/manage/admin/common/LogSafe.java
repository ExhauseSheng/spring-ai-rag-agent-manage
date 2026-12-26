package com.example.ragagent.manage.admin.common;

import java.util.regex.Pattern;

/**
 * 日志安全工具（CWE-117 日志注入 / CWE-532 敏感信息入日志）。
 *
 * <p><b>为什么不能只截断</b>：检索/改写失败时异常消息常见「{@code failed for query=用户原文}」，
 * 200 字截断仍会把原文留在日志里；未处理 {@code \r\n} 还能伪造日志行。本工具做四件事：
 * <ol>
 *   <li>取 {@code ClassName: message}，把调用方传入的 secret（用户查询等）**字面替换**成 {@code [query]}；</li>
 *   <li>防御性去敏：URL userinfo 与 token/key/password 类查询参数换成 {@code [redacted]}；</li>
 *   <li>中和控制字符：换行压成空格、其它控制字符剔除，保证单行；</li>
 *   <li>截到 200 字符。</li>
 * </ol>
 * 只用于日志；返回值不参与业务判断。</p>
 */
public final class LogSafe {

    /** 日志里原因字段的最大长度（单行、可检索）。 */
    static final int MAX_REASON_CHARS = 200;

    /** URL 里的 userinfo：{@code scheme://user:pass@host} → {@code scheme://[redacted]@host}。 */
    private static final Pattern URL_USERINFO = Pattern.compile("://[^/@\\s]+@");

    /** 敏感查询参数：{@code ?token=abc} / {@code &api_key=abc} → {@code ?token=[redacted]}。 */
    private static final Pattern SENSITIVE_PARAM = Pattern.compile(
            "([?&](?:token|key|api_key|access_token|password)=)[^&\\s]+",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern LINE_BREAK = Pattern.compile("\\R");

    /** 除制表符外的控制字符（含 NUL/BEL/ESC，可用于伪造日志行）。 */
    private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cntrl}&&[^\\t]]");

    private LogSafe() {
    }

    /**
     * 生成可安全落盘的异常原因。
     *
     * @param t       异常（可为 null）
     * @param secrets 需要从消息里抹掉的敏感字面量（用户查询/子查询等；null 或空忽略）
     */
    public static String reason(Throwable t, String... secrets) {
        if (t == null) {
            return "";
        }
        String message = t.getMessage();
        String text = t.getClass().getSimpleName() + (message == null || message.isBlank()
                ? "" : ": " + message);
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isBlank()) {
                    text = text.replace(secret, "[query]");
                }
            }
        }
        text = URL_USERINFO.matcher(text).replaceAll("://[redacted]@");
        text = SENSITIVE_PARAM.matcher(text).replaceAll("$1[redacted]");
        text = LINE_BREAK.matcher(text).replaceAll(" ");
        text = CONTROL_CHARS.matcher(text).replaceAll("");
        text = text.strip();
        return text.length() <= MAX_REASON_CHARS ? text : text.substring(0, MAX_REASON_CHARS);
    }
}