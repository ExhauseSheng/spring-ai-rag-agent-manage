package com.example.ragagent.manage.admin.table;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A6 卡片 PII 过滤（§8.1/§8.2 复审口径）。
 *
 * <ul>
 *   <li><b>列名进卡、值不进</b>：姓名/学号/电话/客户等列名与类型保留，避免“学号 003 是谁”搜不到表；</li>
 *   <li><b>示例值</b>只允许「DIM/TIME + 安全白名单列 + 非 PII 列」，再走 {@link ColumnSampleMasker}；</li>
 *   <li><b>caption</b> 按 PII 模式脱敏：保留年级/班级/科目/成绩/花名册等非 PII 词，只掩人名/学号/电话/
 *       邮箱/身份证/客户名；脱敏后过短才退回 {@code [已脱敏表]}。</li>
 * </ul>
 */
public final class CardPiiFilter {

    /** 整列「示例值」排除（列名仍进卡）。 */
    private static final Pattern VALUE_DENY = Pattern.compile(
            "姓名|学生姓名|联系人|客户|客户名称|客户名|供应商|负责人|经办人|学号|工号|员工号|"
                    + "人员编号|身份证|银行卡|账号|电话|手机|邮箱|地址|编号|序号|编码|代码");
    /** 示例值白名单（DIM/TIME 语义列）。 */
    private static final Pattern VALUE_ALLOW = Pattern.compile(
            "班级|班号|部门|科室|组织|事业部|团队|区域|地区|城市|省份|国家|月份|季度|年份|年度|"
                    + "类别|类型|状态|阶段|科目|课程|单位|行业|渠道");
    /** caption 中直接掩掉的号类。 */
    private static final Pattern ID_IN_TEXT = Pattern.compile(
            "(学号|工号|员工号|身份证|银行卡|账号|电话|手机号|联系方式)[\\s:：]*[A-Za-z0-9-]{3,}");
    /** caption 中的「人名候选」：2–4 个汉字（懒惰，避免吃掉“的”）+ 可选空格，后接 的/成绩/称谓。 */
    private static final Pattern PERSON_CANDIDATE = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,4}?)\\s*(?=的成绩单|的成绩表|的成绩|成绩单|成绩表|成绩|分数|名册|名单|先生|女士|同学)");
    /** 人名候选里的「非人名」语义词（年级/班级等），命中则不当人名掩掉。 */
    private static final Pattern SAFE_TOKEN = Pattern.compile(
            "年级|班|级|科|系|院|部|队|组|考试|期末|期中|花名册|清单|明细|报表|统计");
    /** 整条就是 2–4 个汉字且不含表类词（极可能只是人名）→ 视为不可用标题。 */
    private static final Pattern BARE_NAME = Pattern.compile("^[\\u4e00-\\u9fa5]{2,4}$");
    /** 安全表类词（BARE_NAME 例外）。 */
    private static final Pattern SAFE_TABLE_WORD = Pattern.compile(
            "成绩|花名册|清单|明细|报表|统计|汇总|记录|列表|台账|数据|信息|目录");
    /** 客户名（客户+2-4 汉字）。 */
    private static final Pattern CUSTOMER_NAME = Pattern.compile(
            "客户[\\u4e00-\\u9fa5]{2,4}");
    /** 邮箱/电话/身份证/银行卡/超长数字（caption 用）。 */
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern PHONE = Pattern.compile(
            "(?<![\\d])(?:\\+?86[-\\s]?)?1[3-9]\\d{9}(?![\\d])");
    private static final Pattern ID_CARD = Pattern.compile(
            "(?<![0-9A-Za-z])\\d{17}[0-9Xx](?![0-9A-Za-z])");
    private static final Pattern LONG_DIGITS = Pattern.compile("\\d(?:[\\s-]?\\d){5,}");

    private static final Set<String> SAMPLE_TYPES = Set.of("TEXT", "DATE", "DATETIME");
    private static final Set<String> SAMPLE_GROUPS = Set.of("DIM", "TIME");

    private CardPiiFilter() {
    }

    /** 列是否允许出现示例值（列名始终允许进卡）。 */
    public static boolean sampleAllowed(String headerText, String normalizedName, String type,
                                        String group, boolean needsReview) {
        if (needsReview || type == null || group == null) {
            return false;
        }
        if (!SAMPLE_TYPES.contains(type.toUpperCase(Locale.ROOT))
                || !SAMPLE_GROUPS.contains(group.toUpperCase(Locale.ROOT))) {
            return false;
        }
        String text = (headerText == null ? "" : headerText) + "|"
                + (normalizedName == null ? "" : normalizedName);
        String lower = text.toLowerCase(Locale.ROOT);
        return VALUE_ALLOW.matcher(lower).find() && !VALUE_DENY.matcher(lower).find();
    }

    /** 日期/年月格式：TIME 样例要保留（`2026-01`、`2026年1月`、`2026-01-05`），不能被号码规则掩掉。 */
    private static final Pattern DATE_LIKE = Pattern.compile(
            "^\\d{4}([-/]\\d{1,2}([-/]\\d{1,2})?|年(\\d{1,2}月)?(\\d{1,2}日)?)?$");

    /** 示例值脱敏：日期/年月原样保留（限长），其余走号码/邮箱等掩码。 */
    public static String maskSample(String value, int maxChars) {
        if (value == null) {
            return "";
        }
        String text = Normalizer.normalize(value, Normalizer.Form.NFKC).strip();
        int max = Math.max(1, maxChars);
        if (DATE_LIKE.matcher(text).matches()) {
            return text.length() <= max ? text : text.substring(0, max);
        }
        return ColumnSampleMasker.mask(text, max, false);
    }

    /**
     * caption 脱敏（§8.1）：保留非 PII 词；掩人名/号类/客户名；清洗控制字符并限长。
     * 脱敏后有效长度 < 4 → 返回 null（调用方用 {@code [已脱敏表]} / {@code 表N}）。
     */
    public static String maskCaption(String raw, int maxChars) {
        if (raw == null) {
            return null;
        }
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
                .replaceAll("\\p{Cntrl}", " ").strip();
        if (BARE_NAME.matcher(text).matches() && !SAFE_TABLE_WORD.matcher(text).find()) {
            return null;   // 「张三」这类纯人名标题无法安全保留
        }
        text = EMAIL.matcher(text).replaceAll("<masked>");
        text = PHONE.matcher(text).replaceAll("<masked>");
        text = ID_CARD.matcher(text).replaceAll("<masked>");
        text = LONG_DIGITS.matcher(text).replaceAll("<masked>");
        text = ID_IN_TEXT.matcher(text).replaceAll("$1<masked>");
        text = CUSTOMER_NAME.matcher(text).replaceAll("客户<masked>");
        text = maskPersonCandidates(text);
        text = text.replaceAll("\\s+", " ").strip();
        String visible = text.replace("<masked>", "").strip();
        if (visible.length() < 2) {
            return null;
        }
        int max = Math.max(1, maxChars);
        return text.length() <= max ? text : text.substring(0, max);
    }

    /** 逐个人名候选判断：含「年级/班/科…」等语义词的保留（可剥掉前缀语义词后再判），其余（含空格/中段/4 字名）掩掉。 */
    private static String maskPersonCandidates(String text) {
        var matcher = PERSON_CANDIDATE.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        int cursor = 0;
        while (matcher.find()) {
            String token = matcher.group(1);
            String masked = maskedPartOf(token);
            if (masked == null) {
                continue;
            }
            int strip = token.length() - masked.length();
            out.append(text, cursor, matcher.start() + strip);
            out.append("<masked>");
            cursor = matcher.end();
        }
        out.append(text, cursor, text.length());
        return out.toString();
    }

    /**
     * 返回需要掩的人名部分；全量安全返回 null。
     * 例：「级张三」→「张三」；「年级三班」→ null（整词是班级语义）。
     */
    private static String maskedPartOf(String token) {
        String current = token;
        while (current.length() >= 2 && SAFE_TOKEN.matcher(current).find()) {
            if (current.length() == 2) {
                return null;
            }
            String next = current.substring(1);
            if (next.length() < 2) {
                return null;
            }
            current = next;
        }
        return SAFE_TOKEN.matcher(current).find() ? null : current;
    }
}