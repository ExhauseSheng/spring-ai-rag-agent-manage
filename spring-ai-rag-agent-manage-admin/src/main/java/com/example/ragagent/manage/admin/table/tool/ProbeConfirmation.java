package com.example.ragagent.manage.admin.table.tool;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.example.ragagent.manage.admin.table.TableSearchService.ColumnSummary;
import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * probe 确认（设计 §5.2）：top1 分数过阈值后，还要求问题与表名/列名有**实体 token** 重叠。
 *
 * <p>纯泛词（有多少人/几个人/多少个/合计/排名…）不算确认；2 字 token 只有与列名精确相等
 * （如「金额」「学号」）才算，避免「三班」这类短词随机关联到「一年级三班花名册」。</p>
 *
 * <p><b>口径裁定（2026-12-28 组长）</b>：保持严格——2 字短实体（如「三班」）哪怕出现在 caption 里也
 * 不单独确认；「三班有多少人」仍走 RAG。设计 §5.2 的「≥2 字」按「列名精确/包含」解释；
 * 若要支持短实体，走后续 C 多轮会话补全，不在 B2 放宽。</p>
 */
public final class ProbeConfirmation {

    /** 泛词/疑问词，不作为确认 token。 */
    private static final Set<String> GENERIC = Set.of(
            "多少", "几个", "几条", "几行", "几笔", "几项", "多少人", "几个人", "多少个", "多少条",
            "人数", "数量", "个数", "总数", "总量", "共计", "统计", "合计", "总计", "平均",
            "总和", "求和", "汇总", "占比", "比例", "最大", "最小", "最多", "最少", "最高",
            "最低", "排名", "前几", "有哪些", "列出", "列举", "所有", "全部", "不同", "去重",
            "唯一", "一共", "总共");

    private static final Pattern HAN_RUN = Pattern.compile("\\p{IsHan}+");
    private static final Pattern WORD_RUN = Pattern.compile("[a-zA-Z0-9]+");

    /** 实体片段的最大扫描长度（避免长问句 O(n·L) 膨胀）。 */
    private static final int MAX_ENTITY_WINDOW = 8;
    private static final int MIN_HAN_WINDOW = 3;

    private ProbeConfirmation() {
    }

    /** @return true=问题与 top1 表名/列名有实体重叠（可进 Tool）。 */
    public static boolean confirms(String question, TableHit hit) {
        if (question == null || hit == null) {
            return false;
        }
        String q = IntentRuleMatcher.normalize(question);
        String caption = IntentRuleMatcher.normalize(hit.caption());
        java.util.List<String> columns = new java.util.ArrayList<>();
        if (hit.columns() != null) {
            for (ColumnSummary column : hit.columns()) {
                String name = IntentRuleMatcher.normalize(column.normalizedName());
                if (name.isEmpty()) {
                    name = IntentRuleMatcher.normalize(column.headerText());
                }
                if (!name.isEmpty()) {
                    columns.add(name);
                }
            }
        }
        // 表名整体包含（caption 足够长时最可靠）
        if (caption.length() >= 3 && q.contains(caption)) {
            return true;
        }
        // 列名整体出现在问题里（如「金额最高的是谁」）
        for (String column : columns) {
            if (column.length() >= 2 && q.contains(column)) {
                return true;
            }
        }
        // 汉字 n-gram：≥3 字允许与表名/列名包含；2 字只允许列名精确相等
        Matcher han = HAN_RUN.matcher(q);
        while (han.find()) {
            String run = han.group();
            int max = Math.min(MAX_ENTITY_WINDOW, run.length());
            for (int len = max; len >= MIN_HAN_WINDOW; len--) {
                for (int start = 0; start + len <= run.length(); start++) {
                    String token = run.substring(start, start + len);
                    if (GENERIC.contains(token)) {
                        continue;
                    }
                    if (caption.contains(token) || columns.stream().anyMatch(c -> c.contains(token))) {
                        return true;
                    }
                }
            }
        }
        for (String column : columns) {
            if (column.length() == 2 && !GENERIC.contains(column) && q.contains(column)) {
                return true;
            }
        }
        // 字母/数字实体（如 A-102、003、DeepSeek）与表名/列名重叠
        Matcher word = WORD_RUN.matcher(q);
        while (word.find()) {
            String token = word.group();
            if (token.length() < 2 || GENERIC.contains(token)) {
                continue;
            }
            if (caption.contains(token)
                    || columns.stream().anyMatch(c -> c.contains(token))) {
                return true;
            }
        }
        return false;
    }

    /** 供测试/排查：列名列表。 */
    static java.util.List<String> columnNames(TableHit hit) {
        java.util.List<String> names = new java.util.ArrayList<>();
        if (hit == null || hit.columns() == null) {
            return names;
        }
        for (ColumnSummary column : hit.columns()) {
            names.add(column.normalizedName() == null ? column.headerText()
                    : column.normalizedName());
        }
        return names;
    }
}