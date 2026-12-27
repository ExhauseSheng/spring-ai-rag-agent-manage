package com.example.ragagent.manage.admin.table;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 表格提取配置（{@code app.table.extraction.*}，**默认关闭**）。
 *
 * <p>默认关 = 不读文件、不建表、不写库：chunks/向量/检索逐字节不变（§8.1）。
 * A5 列字典配置（{@code app.table.column-dictionary.*}）随 A5 一起落地，本批不引入。</p>
 */
@Component
@ConfigurationProperties(prefix = "app.table.extraction")
public class TableProperties {

    /** 总开关：默认关（关闭时 ParseTaskService 不触发任何提取/落库）。 */
    private boolean enabled = false;
    /** 每文档最大表数；超出丢弃剩余 → PARTIAL。 */
    private int maxTablesPerDoc = 50;
    /** 每表最大行数；超出截断 → PARTIAL。 */
    private int maxRowsPerTable = 10_000;
    /** 每表最大列数；超出截断 → PARTIAL。 */
    private int maxColsPerTable = 200;
    /** 每表最大非空单元格；超出整表 REJECTED。 */
    private int maxCellsPerTable = 50_000;
    /** 每文档最大非空单元格；超出后续表 REJECTED。 */
    private int maxCellsPerDoc = 200_000;
    /** 单元格文本上限（超出截断 + warning）。 */
    private int maxCellChars = 4_000;
    /** 每表合并区域上限；超出丢弃后续展开 + warning。 */
    private int maxMergedRegions = 10_000;
    /** 整档抽取超时（毫秒）。 */
    private long extractTimeoutMs = 60_000L;
    /** 日期/时间落库时区。 */
    private String timezone = "Asia/Shanghai";
    /** xlsx：是否保留隐藏行列（默认 false = 跳过，不把隐藏内容送检索）。 */
    private boolean includeHidden = false;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaxTablesPerDoc() { return maxTablesPerDoc; }
    public void setMaxTablesPerDoc(int maxTablesPerDoc) {
        this.maxTablesPerDoc = maxTablesPerDoc;
    }
    public int getMaxRowsPerTable() { return maxRowsPerTable; }
    public void setMaxRowsPerTable(int maxRowsPerTable) { this.maxRowsPerTable = maxRowsPerTable; }
    public int getMaxColsPerTable() { return maxColsPerTable; }
    public void setMaxColsPerTable(int maxColsPerTable) { this.maxColsPerTable = maxColsPerTable; }
    public int getMaxCellsPerTable() { return maxCellsPerTable; }
    public void setMaxCellsPerTable(int maxCellsPerTable) {
        this.maxCellsPerTable = maxCellsPerTable;
    }
    public int getMaxCellsPerDoc() { return maxCellsPerDoc; }
    public void setMaxCellsPerDoc(int maxCellsPerDoc) { this.maxCellsPerDoc = maxCellsPerDoc; }
    public int getMaxCellChars() { return maxCellChars; }
    public void setMaxCellChars(int maxCellChars) { this.maxCellChars = maxCellChars; }
    public int getMaxMergedRegions() { return maxMergedRegions; }
    public void setMaxMergedRegions(int maxMergedRegions) {
        this.maxMergedRegions = maxMergedRegions;
    }
    public long getExtractTimeoutMs() { return extractTimeoutMs; }
    public void setExtractTimeoutMs(long extractTimeoutMs) {
        this.extractTimeoutMs = extractTimeoutMs;
    }
    public String getTimezone() { return timezone; }
    public void setTimezone(String timezone) { this.timezone = timezone; }
    public boolean isIncludeHidden() { return includeHidden; }
    public void setIncludeHidden(boolean includeHidden) { this.includeHidden = includeHidden; }
}