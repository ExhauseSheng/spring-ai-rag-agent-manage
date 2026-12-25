package com.example.ragagent.manage.admin.ocr;

/** 测试辅助：非 OCR、不占端口的存活进程（替代 python -c sleep，避免 python 孤儿）。 */
public final class Sleeper {
    public static void main(String[] args) throws Exception {
        Thread.sleep(30_000L);
    }
}