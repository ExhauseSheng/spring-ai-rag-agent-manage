package com.example.ragagent.manage.admin.eval.dto;

import java.util.List;

/** 反馈分页（G8c；total/size/current 均为 int，规避全局 Long→String 序列化）。 */
public record FeedbackPage(int total, int size, int current, List<FeedbackView> records) {
}