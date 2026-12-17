package com.example.ragagent.manage.admin.eval.dto;

import java.util.List;

/** 评测运行分页（total/size/current 全部 int）。 */
public record EvalRunPage(int total, int size, int current, List<EvalRunView> records) {
}