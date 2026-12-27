package com.example.ragagent.manage.admin.table.tool;

/**
 * 模型传入的结构化筛选（设计 §1.1/§2）：只有 column/op/value，**没有 SQL 片段**。
 */
public record ToolFilter(String column, String op, Object value) {

    /** 白名单 op（与设计 §2 完全一致）。 */
    public enum Op {
        EQ("eq"), NE("ne"), CONTAINS("contains"), IN("in"), GT("gt"), GTE("gte"),
        LT("lt"), LTE("lte"), BETWEEN("between"), IS_NULL("is_null"), NOT_NULL("not_null");

        private final String wire;

        Op(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static Op fromWire(String value) {
            if (value == null) {
                return null;
            }
            for (Op op : values()) {
                if (op.wire.equals(value)) {
                    return op;
                }
            }
            return null;
        }
    }
}