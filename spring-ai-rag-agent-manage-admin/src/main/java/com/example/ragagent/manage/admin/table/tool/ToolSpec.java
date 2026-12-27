package com.example.ragagent.manage.admin.table.tool;

/**
 * 一只工具的注册信息：名字 + 描述 + **规范 JSON Schema**（设计 §1）。
 *
 * <p>Stage1 注册时用 {@code name/description/parametersJson} 构造 tool 定义，
 * 不从 Java 方法反射生成 schema。</p>
 */
public record ToolSpec(String name, String description, String parametersJson) {
}