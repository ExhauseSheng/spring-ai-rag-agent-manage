package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * B1-A 查表题路由（纯正则 + 全局开关）：判断一个问题是否该改走 hybrid。
 *
 * <p><b>规则</b>（与方案 §1.1 一致，大小写不敏感）：
 * {@code 显式速查表词} 或 {@code 「第N题」 + 查找词}。只认「答案/速查/配对/判断/填空/选词/
 * 对错/正确/错误/TRUE/FALSE/NOT GIVEN/字母/选项」这类查找词，<b>不把「第N题」单独当信号</b>——
 * 否则泛指题也会被拉去 hybrid，白白改变其它题的检索路径。</p>
 *
 * <p><b>精度证据</b>（golden-set-v2，99 题）：只命中 T01/T02/T03/T04/M01 五题，
 * <b>20 道 no_answer 命中 0</b>。已登记误伤面：产品侧「第 3 题答案是什么」这类无答案题
 * 在路由层无法判定答案存在性，会命中——本批不改生成/拒答逻辑，靠「20 题拒答不降」守住。</p>
 *
 * <p>本类不查库、不调模型、不读会话；只有一次字符串匹配，开销可忽略。</p>
 */
@Component
public class TableLookupRouter {

    /** 归一化后的规则名（进日志/回执，便于统计命中面）。 */
    public static final String PATTERN_EXPLICIT_TABLE = "explicit-table";
    public static final String PATTERN_NUMBERED_LOOKUP = "numbered-question+lookup-word";

    /** 显式速查表/答案表说法。 */
    static final Pattern EXPLICIT_TABLE = Pattern.compile("答案速查表|速查表|答案表|答案速查");

    /**
     * 「第 N 题」：N 可为阿拉伯/中文数字，支持复合题号（{@code 第 4、5 题} / {@code 第 4-6 题} /
     * {@code 第4和5题}）。group(1) 是题号段（含分隔符），由 {@link #questionNumbers(String)} 展开。
     */
    static final Pattern NUMBERED_Q = Pattern.compile(
            "第\\s*([0-9一二三四五六七八九十百两零]+"
                    + "(?:\\s*[、，,和与至\\-~]\\s*[0-9一二三四五六七八九十百两零]+)*)\\s*题");

    /** 复合题号的分隔符（同题多问）。 */
    private static final String COMPOUND_SEPARATOR = "[、，,和与]";
    /** 题号区间的分隔符（{@code 4-6} / {@code 4~6} / {@code 4至6}）。 */
    private static final String RANGE_SEPARATOR = "[-~至]";
    /** 区间展开的上限（超出只取两端，避免 {@code 第 1-9999 题} 撑爆列表）。 */
    private static final int MAX_RANGE_EXPANSION = 20;
    /** 阿拉伯题号的位数上限（超过直接视为解析失败，不抛 NumberFormatException）。 */
    private static final int MAX_ARABIC_DIGITS = 10;
    /**
     * 题号总数上限（DoS 护栏）：{@code 第1、2、…、9999题} 这种长问题会让列表与后续
     * 「题号 × 候选 × 内容扫描」膨胀。达到上限即停止收集，正常问题远不到 32。
     */
    static final int MAX_QUESTION_NUMBERS = 32;
    /** 问题长度上限（DoS 护栏）：超过不路由（不报错、不拒绝请求，只是不走表题路由）。 */
    static final int MAX_ROUTABLE_QUESTION_CHARS = 2000;
    /** 证据扫描的内容长度上限（DoS 护栏）：本库 chunk ≤800，正常零影响；防超长 chunk 触发全量扫描。 */
    static final int MAX_EVIDENCE_SCAN_CHARS = 4096;

    /** 查找/对答案类词（英文大写形式靠 CASE_INSENSITIVE 覆盖）。 */
    static final Pattern LOOKUP_TYPE = Pattern.compile(
            "答案|速查|配对|判断|填空|选词|对错|正确|错误|TRUE|FALSE|NOT\\s*GIVEN|字母|选项",
            Pattern.CASE_INSENSITIVE);

    /** 路由判定结果：{@code pattern=null} 表示未命中。 */
    public record Route(boolean applied, String pattern) {
    }

    private static final Route NOT_ROUTED = new Route(false, null);

    private final RetrievalProperties props;

    public TableLookupRouter(RetrievalProperties props) {
        this.props = props;
    }

    /** 全局开关状态（默认 false）。 */
    public boolean isEnabled() {
        return props != null && props.getTableRoute() != null && props.getTableRoute().isEnabled();
    }

    /** 路由判定：开关关闭、问题为空、或问题超长（DoS 护栏）→ 不路由。 */
    public Route route(String question) {
        if (!isEnabled() || question == null || question.isBlank()) {
            return NOT_ROUTED;
        }
        if (question.length() > MAX_ROUTABLE_QUESTION_CHARS) {
            // 超长问题（如「第1、2、…、9999题」）不路由：不起作用更不打日志，只是退回原检索路径
            return NOT_ROUTED;
        }
        if (EXPLICIT_TABLE.matcher(question).find()) {
            return new Route(true, PATTERN_EXPLICIT_TABLE);
        }
        if (NUMBERED_Q.matcher(question).find() && LOOKUP_TYPE.matcher(question).find()) {
            return new Route(true, PATTERN_NUMBERED_LOOKUP);
        }
        return NOT_ROUTED;
    }

    /** 便捷判定（只关心是否命中时用）。 */
    public boolean shouldRoute(String question) {
        return route(question).applied();
    }

    /**
     * 从问题里抽出被问到的题号（B1-A 守卫用）：阿拉伯数字与中文数字（1–99 与「百」）。
     *
     * <p>「第 N 题」是唯一来源；显式速查表题不强求题号（如「给我答案表」）。</p>
     */
    public static List<Integer> questionNumbers(String question) {
        List<Integer> out = new ArrayList<>();
        if (question == null || question.isBlank()) {
            return out;
        }
        Matcher matcher = NUMBERED_Q.matcher(question);
        while (matcher.find() && out.size() < MAX_QUESTION_NUMBERS) {
            collectNumbers(matcher.group(1), out);
        }
        return out;
    }

    /**
     * 展开一段题号文本（可能有复合分隔符与区间）：{@code "4、5" → [4,5]}、{@code "4-6" → [4,5,6]}。
     *
     * <p>总量封顶 {@link #MAX_QUESTION_NUMBERS}（DoS 护栏）：达到上限立刻停止，不再解析后面的题号。</p>
     */
    private static void collectNumbers(String spec, List<Integer> out) {
        for (String part : spec.split(COMPOUND_SEPARATOR)) {
            if (out.size() >= MAX_QUESTION_NUMBERS) {
                return;
            }
            String token = part.trim();
            if (token.isEmpty()) {
                continue;
            }
            String[] bounds = token.split(RANGE_SEPARATOR);
            if (bounds.length == 2) {
                int from = parseNumberToken(bounds[0]);
                int to = parseNumberToken(bounds[1]);
                if (from > 0 && to >= from && to - from <= MAX_RANGE_EXPANSION) {
                    for (int n = from; n <= to && out.size() < MAX_QUESTION_NUMBERS; n++) {
                        out.add(n);
                    }
                } else {
                    // 倒序/超大区间：只取两端，不做无界展开
                    if (from > 0) {
                        out.add(from);
                    }
                    if (to > 0 && to != from && out.size() < MAX_QUESTION_NUMBERS) {
                        out.add(to);
                    }
                }
            } else {
                int value = parseNumberToken(token);
                if (value > 0) {
                    out.add(value);
                }
            }
        }
    }

    /**
     * 单个题号 → 整数；解析不出来返回 0（**不抛异常**：{@code 第 999999999999 题} 曾把 500 打出来）。
     */
    private static int parseNumberToken(String token) {
        String text = token == null ? "" : token.trim();
        if (text.isEmpty()) {
            return 0;
        }
        if (text.chars().allMatch(Character::isDigit)) {
            if (text.length() > MAX_ARABIC_DIGITS) {
                return 0; // 位数受限：超长数字直接视为无题号
            }
            try {
                long value = Long.parseLong(text);
                return value > Integer.MAX_VALUE ? 0 : (int) value;
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return chineseNumber(text);
    }

    /**
     * 候选内容里是否有该题号的**题行形态**证据（B1-A 守卫；宽口径会把页码/金额/ISBN 当证据）。
     *
     * <p>只认三种形态：① {@code 第 N 题}；② 行首（可带 {@code |} 与空白）的 {@code N.} / {@code | N |} /
     * {@code (N)}；③ 表格里被竖线夹住的 {@code | N |}（表格行数字单元格）。行中裸数字（{@code 价格 99 元}）、
     * 页码行（{@code 单独一行的 99}）、章节号（{@code 1.1 安装步骤}）、{@code 本页为第 99 页}、
     * {@code 978-99-1234} 这类都不算证据。</p>
     */
    public static boolean hasNumberEvidence(String content, int number) {
        if (content == null || content.isEmpty() || number <= 0) {
            return false;
        }
        String n = Integer.toString(number);
        // 只扫前 MAX_EVIDENCE_SCAN_CHARS 字符（DoS 护栏）：本库 chunk ≤800，正常零影响
        String scanned = content.length() <= MAX_EVIDENCE_SCAN_CHARS
                ? content : content.substring(0, MAX_EVIDENCE_SCAN_CHARS);
        // 按需编译：路由题一次最多 5 个候选，编译开销可忽略；不做静态缓存（题号来自用户输入，
        // 长跑会无界增长，恶意用户能用不同题号撑内存）
        return Pattern.compile(
                        "第\\s*" + n + "\\s*题"
                                // 行首：题号后面必须还有内容（. | ： ) 等）。**不要 `$` 分支**：
                                // 书籍/PDF 文字层里「单独一行的 99」通常是页码，会被误当题号证据；
                                // `\\.(?!\\d)`：`1.1 安装步骤` 是章节号，不是「第 1 题」的证据
                                + "|(?m)^[ \\t]*(?:\\|[ \\t]*)?" + n + "[ \\t]*(?:\\||\\.(?!\\d)|。|、|\\)|）|:|：)"
                                // 表格单元格：| N |
                                + "|\\|[ \\t]*" + n + "[ \\t]*\\|"
                                // 括号题号：(N)
                                + "|\\([ \\t]*" + n + "[ \\t]*\\)")
                .matcher(scanned).find();
    }

    /**
     * 中文数字 → 整数：按「段」累加（{@code 一百二十 → 120}，{@code 一百零五 → 105}，
     * {@code 十二 → 12}）；解析失败返回 0。
     */
    private static int chineseNumber(String text) {
        int total = 0;
        int current = 0;
        boolean seen = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '百') {
                current = (current == 0 ? 1 : current) * 100;
                total += current;
                current = 0;
                seen = true;
            } else if (c == '十') {
                current = (current == 0 ? 1 : current) * 10;
                total += current;
                current = 0;
                seen = true;
            } else if (c == '零') {
                seen = true; // 占位符，不影响数值
            } else {
                int digit = chineseDigit(c);
                if (digit < 0) {
                    return 0;
                }
                current += digit;
                seen = true;
            }
        }
        return seen ? total + current : 0;
    }

    private static int chineseDigit(char c) {
        return switch (c) {
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }
}