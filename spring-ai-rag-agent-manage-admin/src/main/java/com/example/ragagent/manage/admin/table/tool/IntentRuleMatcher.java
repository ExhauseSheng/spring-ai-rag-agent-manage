package com.example.ragagent.manage.admin.table.tool;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 意图门规则匹配（设计 §5.2）：纯字符串判断，不查库、不调模型。
 *
 * <p>强规则（表引用/表名/列/精确号/题号查表）仍需后续 `search_tables` 拿 tableId；
 * 弱规则（数量/聚合/排名/枚举）要经一次 probe 确认；产品操作类问题一律负向（RAG）。</p>
 */
public final class IntentRuleMatcher {

    /** 规则名（与设计 §5.2 一致，进 meta/log）。 */
    public enum Rule {
        TABLE_REF("TABLE_REF", Strength.STRONG),
        TABLE_ARTIFACT("TABLE_ARTIFACT", Strength.STRONG),
        TABLE_NAME("TABLE_NAME", Strength.STRONG),
        EXACT_LOOKUP("EXACT_LOOKUP", Strength.STRONG),
        TABLE_COLUMN("TABLE_COLUMN", Strength.STRONG),
        TABLE_LOOKUP("TABLE_LOOKUP", Strength.STRONG),
        TABLE_COUNT("TABLE_COUNT", Strength.WEAK),
        TABLE_AGG("TABLE_AGG", Strength.WEAK),
        TABLE_RANK("TABLE_RANK", Strength.WEAK),
        TABLE_ENUM("TABLE_ENUM", Strength.WEAK),
        PRODUCT_OP("PRODUCT_OP", Strength.NEGATIVE),
        USAGE_OP("USAGE_OP", Strength.NEGATIVE);

        private final String wire;
        private final Strength strength;

        Rule(String wire, Strength strength) {
            this.wire = wire;
            this.strength = strength;
        }

        public String wire() {
            return wire;
        }

        public Strength strength() {
            return strength;
        }
    }

    /** 规则强度。 */
    public enum Strength {
        STRONG, WEAK, NEGATIVE
    }

    /** 表引用（强）：不认裸「表格」，避免「表格怎么用」这类用法问题误触发。 */
    private static final Pattern TABLE_REF = Pattern.compile(
            "这张表|该表|上表|表中|表里|表内|这张表格|表格中|表格里|表格的");

    private static final Pattern TABLE_ARTIFACT = Pattern.compile(
            "花名册|清单|明细|报表|台账|统计表|速查表|名单");

    private static final Pattern TABLE_LOOKUP = Pattern.compile(
            "第\\s*[0-9一二三四五六七八九十百两零]+\\s*题.*(答案|选项|表)|速查表");

    /** 精确号：列关键词 + 值（值必含数字/字母/@/点，避免「编号是什么」误判）。 */
    private static final Pattern EXACT_LOOKUP = Pattern.compile(
            "(学号|工号|编号|身份证|手机号|电话|订单号|邮箱)\\s*[:：]?\\s*([A-Za-z0-9@._-]{2,})");

    /**
     * 列/结构（强）：只认明确说法（列名/哪些列/字段名/表头/表结构/schema/表的标题…）；
     * 裸「列/字段/标题」会误伤「列车/列表/文档标题/字段是什么」，已移除。
     */
    private static final Pattern TABLE_COLUMN = Pattern.compile(
            "列名|哪一?列|哪些列|哪列|字段名|字段有哪些|有哪些字段|表头|表结构|schema"
                    + "|表格?的(标题|列)|表的(列|标题)");

    private static final Pattern TABLE_COUNT = Pattern.compile(
            "多少(人|个|条|行|笔|项)|几(人|个|条|行|笔)|总数|总量|共计|统计.*(人数|数量|个数)");

    private static final Pattern TABLE_AGG = Pattern.compile(
            "平均|总和|合计|总计|最大|最小|求和|汇总|占比|比例");

    private static final Pattern TABLE_RANK = Pattern.compile(
            "排名|前\\s*\\d+|后\\s*\\d+|最多|最少|最高|最低|top\\s*\\d+",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern TABLE_ENUM = Pattern.compile(
            "有哪些|列出|列举|所有|全部|不同|去重|唯一");

    /** 产品操作类（负向，优先级最高）：上传/导入/导出/删除/权限/设置/重建/配置。 */
    private static final Pattern PRODUCT_OP = Pattern.compile(
            "上传|导入|导出|删除|权限|设置|重建|配置");

    /**
     * 用法/说明类（负向，与 PRODUCT_OP 同级）：模板/下载/填写/怎么用…；「这份清单是什么」这类
     * 指代 + 是什么也归负向，避免 artifact 词把它拉进工具链。
     */
    private static final Pattern USAGE_OP = Pattern.compile(
            "怎么(用|填|做|排|操作|设置)|如何(用|填|做|操作)|模板|下载|填写|用法|使用说明|功能入口"
                    + "|(这份|这个|那个)[^，。！？?]{0,8}(是什么|指什么)");

    private IntentRuleMatcher() {
    }

    /** 产品操作类问题一律 RAG（避免「表格数据怎么导出」误触发）。 */
    public static boolean isProductOp(String question) {
        return question != null && PRODUCT_OP.matcher(question).find();
    }

    /** 用法/说明类问题一律 RAG（与产品操作同级，先于强规则）。 */
    public static boolean isUsageOp(String question) {
        return question != null && USAGE_OP.matcher(question).find();
    }

    public static boolean hasTableRef(String question) {
        return question != null && TABLE_REF.matcher(question).find();
    }

    public static boolean hasTableArtifact(String question) {
        return question != null && TABLE_ARTIFACT.matcher(question).find();
    }

    public static boolean hasTableLookup(String question) {
        return question != null && TABLE_LOOKUP.matcher(question).find();
    }

    public static boolean hasTableColumn(String question) {
        return question != null && TABLE_COLUMN.matcher(question).find();
    }

    /** 精确号命中的列关键词（学号/工号/...）；未命中返回 null。 */
    public static String exactLookupColumn(String question) {
        if (question == null) {
            return null;
        }
        Matcher matcher = EXACT_LOOKUP.matcher(question);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 命中的弱规则（按确定性顺序，最多 4 条）。 */
    public static List<Rule> weakRules(String question) {
        if (question == null) {
            return List.of();
        }
        java.util.List<Rule> rules = new java.util.ArrayList<>(4);
        if (TABLE_COUNT.matcher(question).find()) {
            rules.add(Rule.TABLE_COUNT);
        }
        if (TABLE_AGG.matcher(question).find()) {
            rules.add(Rule.TABLE_AGG);
        }
        if (TABLE_RANK.matcher(question).find()) {
            rules.add(Rule.TABLE_RANK);
        }
        if (TABLE_ENUM.matcher(question).find()) {
            rules.add(Rule.TABLE_ENUM);
        }
        return List.copyOf(rules);
    }

    /** 问题归一化（小写、去空白），供表名/列名包含判断。 */
    public static String normalize(String text) {
        return text == null ? "" : text.replaceAll("\\s+", "")
                .toLowerCase(Locale.ROOT);
    }
}