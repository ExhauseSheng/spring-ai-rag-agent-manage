package com.example.ragagent.manage.admin.table;

/**
 * 逻辑列。
 *
 * @param colIndex   逻辑列号（0 起）
 * @param headerText 首行原始表头（可为空）
 * @param headerPath 多行表头 top-down 合并路径（"一级 / 二级"），可为空
 * @param align      对齐 LEFT/CENTER/RIGHT（md 有；docx 为 null）
 */
public record TableColumn(int colIndex, String headerText, String headerPath, String align) {
}