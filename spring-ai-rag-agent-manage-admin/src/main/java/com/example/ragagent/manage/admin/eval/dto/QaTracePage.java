package com.example.ragagent.manage.admin.eval.dto;

import java.util.List;

/** trace 分页出参（total/size/current 全部 int，规避 Long→String 序列化）。 */
public record QaTracePage(int total, int size, int current, List<QaTraceView> records) {
}