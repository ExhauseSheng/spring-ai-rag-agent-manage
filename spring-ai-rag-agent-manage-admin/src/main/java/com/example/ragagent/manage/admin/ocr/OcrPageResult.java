package com.example.ragagent.manage.admin.ocr;

/**
 * 单页识别结果（批 3-A 内部契约）：只要 markdown + 页号 + 耗时。
 *
 * @param pageNo   页号（remote 响应可回显；缺失时用请求页号）
 * @param markdown 识别文本（GFM；表格保持 Markdown 形式）
 * @param elapsedMs 本页耗时（毫秒，≥0；fake 恒 0，保证确定性）
 */
public record OcrPageResult(int pageNo, String markdown, long elapsedMs) {
}