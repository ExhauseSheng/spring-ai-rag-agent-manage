package com.example.ragagent.manage.admin.table;

import java.io.InputStream;

/**
 * 表格提取 SPI：一种文件格式一个实现（docx / md；xlsx 下一批）。
 *
 * <p><b>约定</b>：实现不得关闭调用方流（由 {@link TableExtractionService} 管理）；
 * 任何异常都可由服务层兜成 FAILED，**绝不允许**让文档解析失败。</p>
 */
public interface TableExtractor {

    /** 支持的扩展名（小写，如 docx/md）。 */
    boolean supports(String ext);

    /** 单次打开输入流，产出逻辑表格（合并已展开）。 */
    TableExtractionResult extract(InputStream in, TableExtractContext ctx) throws Exception;

    /** 提取器版本（落 document_table.extractor_version）。 */
    String version();
}