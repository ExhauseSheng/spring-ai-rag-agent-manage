package com.example.ragagent.manage.admin.ocr;

/**
 * 单页识别请求（批 3-A 内部契约）。
 *
 * @param pageNo      1 起的页号（fake 输出按它变化，不许用随机数）
 * @param image       页图（PNG 字节）
 * @param contentType 图片 MIME（如 {@code image/png}，可空）
 * @param lang        语言提示（可空；remote 透传，fake 忽略）
 */
public record OcrPageRequest(int pageNo, byte[] image, String contentType, String lang) {
}