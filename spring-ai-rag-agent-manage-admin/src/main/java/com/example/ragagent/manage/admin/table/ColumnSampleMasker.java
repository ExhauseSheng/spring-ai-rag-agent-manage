package com.example.ragagent.manage.admin.table;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * A5 LLM 样例脱敏：只用于外发请求，不落日志、不入库。
 *
 * <p>顺序：NFKC（全角→半角）→ 邮箱/URL/身份证/电话/银行卡 → **≥4 位连续或带分隔的数字**
 * （学号/编号/单号都按号处理）→ 控制字符清洗 → 限长。表头本身就是 PII 类（学号/编号/姓名/
 * 电话/邮箱/身份证/客户）时，样例一律 {@code <masked>}，宁可少信息也不外发原文。</p>
 */
public final class ColumnSampleMasker {

    /** PII 表头关键字：命中即整列样例不外发。 */
    private static final Pattern PII_HEADER = Pattern.compile(
            "学号|编号|姓名|电话|手机|邮箱|邮件|身份证|银行卡|账号|客户|联系人");

    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern URL = Pattern.compile(
            "(?i)\\b(?:https?://|www\\.)[^\\s]{1,200}");
    /** 手机/座机（含 +86 / 分隔符）。 */
    private static final Pattern PHONE = Pattern.compile(
            "(?<![\\d])(?:\\+?86[-\\s]?)?1[3-9]\\d{9}(?![\\d])|\\b0\\d{2,3}[-\\s]?\\d{7,8}\\b");
    /** 身份证（18 位，末位可 X）。 */
    private static final Pattern ID_CARD = Pattern.compile(
            "(?<![0-9A-Za-z])\\d{17}[0-9Xx](?![0-9A-Za-z])");
    /** ≥4 位数字（允许空格/连字符分隔，如 2026-0001 / 2026 0001）。 */
    private static final Pattern SHORT_ID = Pattern.compile("\\d(?:[\\s-]?\\d){3,}");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\t]]");

    private ColumnSampleMasker() {
    }

    /** 表头是否 PII 类（调用方也可用此决定整列不外发）。 */
    public static boolean isPiiHeader(String headerText) {
        return headerText != null && !headerText.isBlank()
                && PII_HEADER.matcher(headerText).find();
    }

    public static String mask(String raw, int maxChars) {
        return mask(raw, maxChars, false);
    }

    /**
     * @param piiColumn 表头命中 PII 关键字时整列样例不外发（直接 {@code <masked>}）
     */
    public static String mask(String raw, int maxChars, boolean piiColumn) {
        if (raw == null) {
            return "";
        }
        if (piiColumn) {
            return "<masked>";
        }
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        text = EMAIL.matcher(text).replaceAll("<masked>");
        text = URL.matcher(text).replaceAll("<masked>");
        text = ID_CARD.matcher(text).replaceAll("<masked>");
        text = PHONE.matcher(text).replaceAll("<masked>");
        text = SHORT_ID.matcher(text).replaceAll("<masked>");
        text = CONTROL.matcher(text).replaceAll(" ");
        text = text.replaceAll("\\s+", " ").strip();
        int max = Math.max(1, maxChars);
        return text.length() <= max ? text : text.substring(0, max);
    }
}