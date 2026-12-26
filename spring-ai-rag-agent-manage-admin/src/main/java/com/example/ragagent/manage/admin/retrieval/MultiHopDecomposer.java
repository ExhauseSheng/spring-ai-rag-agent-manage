package com.example.ragagent.manage.admin.retrieval;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * B1-B 多跳问题分解（纯规则，不调 LLM）。
 *
 * <p><b>只拆确定的多跳</b>（方案 §1.1 R1–R3）：分号并列、多问号、以及「并列项 + 分别/各自/相比…」
 * 的公共后缀结构。任何拿不准的情况一律不拆 —— 单跳/改写零影响是硬约束（20 道 no_answer 必须 0 拆）。</p>
 *
 * <p>拆出来的子问题交给 {@code RecallService} 各自检索（子路不再 rerank / 不再改写），
 * 任一路异常或部分为空则回退原 query，全部为空则拒答。</p>
 */
@Component
public class MultiHopDecomposer {

    /** 子句最短长度（字）：太短的子句往往是同题补充，不是多跳。 */
    static final int MIN_CLAUSE_CHARS = 8;
    /** 公共后缀最短长度（去掉"分别/相比"后的谓语部分）。 */
    static final int MIN_TAIL_CHARS = 4;
    /** 并列项最短长度。 */
    static final int MIN_ITEM_CHARS = 1;
    /** 最多拆成几路。 */
    static final int MAX_SUBS = 3;

    /** 并列分隔符（R3）。 */
    private static final Pattern PARALLEL = Pattern.compile("和|与|及|以及|、");
    /** R1：中英文分号。 */
    private static final Pattern SEMICOLON = Pattern.compile("[；;]");
    /** R2：问号（≥2 才可能拆）。 */
    private static final Pattern QUESTION_MARK = Pattern.compile("[？?]");
    /** 公共后缀切分点（按此顺序找最早出现、且位于首个并列符之后的位置）。 */
    private static final String[] STRONG_MARKERS = {
        "相比", "对比", "区别", "差异", "分别", "各自", "关于", "在", "对"};
    /** 这些标记词若出现在 tail 头部要去掉（它们只表达"对比"语气，不是谓语）。 */
    private static final String[] TAIL_NOISE = {"相比", "对比", "区别", "差异"};
    /** 纯指代主语：拆出来会丢主语，直接不拆。 */
    private static final List<String> PRONOUN_ITEMS = List.of("它", "该", "上述", "这些", "那些");

    /** 分解结果：{@code decomposed=false} 时 {@code subQueries} 为空。 */
    public record Result(boolean decomposed, List<String> subQueries, String rule) {
        public Result {
            subQueries = subQueries == null ? List.of() : List.copyOf(subQueries);
        }

        static Result notDecomposed() {
            return new Result(false, List.of(), null);
        }
    }

    private final RetrievalProperties props;

    public MultiHopDecomposer(RetrievalProperties props) {
        this.props = props;
    }

    public boolean isEnabled() {
        return props != null && props.getMultihop() != null && props.getMultihop().isEnabled();
    }

    /** 分解入口：开关关闭 / 输入为空 → 不拆。 */
    public Result decompose(String question) {
        if (!isEnabled() || question == null || question.isBlank()) {
            return Result.notDecomposed();
        }
        String text = question.strip();
        if (text.length() < MIN_CLAUSE_CHARS * 2) {
            return Result.notDecomposed();
        }
        int maxSubs = Math.min(MAX_SUBS, Math.max(2, props.getMultihop().getMaxSubQueries()));

        Result result = bySemicolon(text, maxSubs);
        if (result.decomposed()) {
            return result;
        }
        result = byQuestionMarks(text, maxSubs);
        if (result.decomposed()) {
            return result;
        }
        return byParallelItems(text, maxSubs);
    }

    /** R1：按分号拆（各子句已是完整问句，不补公共部分）。 */
    private Result bySemicolon(String text, int maxSubs) {
        List<String> parts = splitKeeping(text, SEMICOLON);
        if (validClauses(parts, maxSubs)) {
            return new Result(true, parts, "semicolon");
        }
        return Result.notDecomposed();
    }

    /** R2：多个问号才拆；任一段过短（如 D08 的"结论比例是多少"）则不拆。 */
    private Result byQuestionMarks(String text, int maxSubs) {
        if (QUESTION_MARK.matcher(text).find() == false) {
            return Result.notDecomposed();
        }
        long count = QUESTION_MARK.matcher(text).results().count();
        if (count < 2) {
            return Result.notDecomposed();
        }
        List<String> parts = splitKeeping(text, QUESTION_MARK);
        if (validClauses(parts, maxSubs)) {
            return new Result(true, parts, "multi-question");
        }
        return Result.notDecomposed();
    }

    /**
     * R3：并列项 + 公共后缀（如「A 与 B 在 X 上有什么不同？」→ 「A在 X 上有什么不同？」+「B在 X 上有什么不同？」）。
     *
     * <p>切分点取「首个并列符之后出现的最早强标记」（相比/对比/…/在/对）。tail 头部的
     * 相比/对比/区别/差异 会被去掉；tail 过短、items 少于 2 个或多于 {@code MAX_SUBS}、
     * 任一子问题短于 {@link #MIN_CLAUSE_CHARS}、或 item 是纯指代词 → 不拆。</p>
     */
    private Result byParallelItems(String text, int maxSubs) {
        boolean hasMarker = false;
        for (String marker : new String[] {"相比", "对比", "区别", "差异", "分别", "各自"}) {
            if (text.contains(marker)) {
                hasMarker = true;
                break;
            }
        }
        if (!hasMarker) {
            return Result.notDecomposed();
        }
        var firstParallel = PARALLEL.matcher(text);
        if (!firstParallel.find()) {
            return Result.notDecomposed();
        }
        int splitAt = -1;
        for (String marker : STRONG_MARKERS) {
            int pos = text.indexOf(marker, firstParallel.end());
            if (pos > 0 && (splitAt < 0 || pos < splitAt)) {
                splitAt = pos;
            }
        }
        if (splitAt < 0) {
            return Result.notDecomposed();
        }
        String prefix = trimPunctuation(text.substring(0, splitAt));
        String tail = text.substring(splitAt);
        boolean strippedNoise = false;
        for (String noise : TAIL_NOISE) {
            if (tail.startsWith(noise)) {
                tail = trimLeadingPunctuation(tail.substring(noise.length()));
                strippedNoise = true;
                break;
            }
        }
        if (!strippedNoise) {
            for (String noise : new String[] {"分别", "各自", "各"}) {
                if (tail.startsWith(noise)) {
                    tail = tail.substring(noise.length());
                    break;
                }
            }
        }
        tail = tail.strip();
        if (tail.length() < MIN_TAIL_CHARS) {
            return Result.notDecomposed();
        }
        List<String> items = new ArrayList<>();
        for (String raw : PARALLEL.split(prefix)) {
            String item = trimPunctuation(raw);
            if (!item.isEmpty()) {
                items.add(item);
            }
        }
        if (items.size() < 2 || items.size() > maxSubs) {
            return Result.notDecomposed();
        }
        if (items.stream().anyMatch(PRONOUN_ITEMS::contains)) {
            return Result.notDecomposed();
        }
        List<String> subs = new ArrayList<>(items.size());
        for (String item : items) {
            if (item.length() < MIN_ITEM_CHARS) {
                return Result.notDecomposed();
            }
            String sub = item + tail;
            if (sub.length() < MIN_CLAUSE_CHARS) {
                return Result.notDecomposed();
            }
            subs.add(sub);
        }
        return new Result(true, subs, "parallel-common-tail");
    }

    private static List<String> splitKeeping(String text, Pattern delimiter) {
        List<String> out = new ArrayList<>();
        for (String part : delimiter.split(text)) {
            String clause = part.strip();
            if (!clause.isEmpty()) {
                out.add(clause);
            }
        }
        return out;
    }

    private static boolean validClauses(List<String> parts, int maxSubs) {
        return parts.size() >= 2 && parts.size() <= maxSubs
                && parts.stream().allMatch(part -> part.length() >= MIN_CLAUSE_CHARS);
    }

    private static String trimPunctuation(String text) {
        return text.strip().replaceAll("^[，,、。；;\\s]+", "").replaceAll("[，,、。；;\\s]+$", "");
    }

    private static String trimLeadingPunctuation(String text) {
        return text.replaceAll("^[，,、。；;\\s]+", "");
    }
}