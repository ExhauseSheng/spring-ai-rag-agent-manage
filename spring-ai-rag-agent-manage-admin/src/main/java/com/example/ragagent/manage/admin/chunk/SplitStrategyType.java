package com.example.ragagent.manage.admin.chunk;

/**
 * 4 种分段策略（功能设计 4.2 已拍板决策 5；P0 范围）。
 * 与 document.split_strategy / knowledge_base.default_strategy 列值一一对应。
 */
public enum SplitStrategyType {

    /** 递归分隔符（通用，默认）：优先在空行、换行、句末标点处切断，尽量不在句子中间切 */
    RECURSIVE_SEPARATOR,

    /** 固定长度：每 N 字切一刀，相邻段重叠 M 字 */
    FIXED_LENGTH,

    /** 按段落：以空行为界分段，过长段落再二次切 */
    PARAGRAPH,

    /** 按标题层级：按文档标题/章节切分，标题作为该段上下文 */
    HEADING;

    /** 解析列值；未知值（脏数据）回退默认策略，保证健壮性。 */
    public static SplitStrategyType from(String value) {
        if (value == null || value.isBlank()) {
            return RECURSIVE_SEPARATOR;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return RECURSIVE_SEPARATOR;
        }
    }
}
