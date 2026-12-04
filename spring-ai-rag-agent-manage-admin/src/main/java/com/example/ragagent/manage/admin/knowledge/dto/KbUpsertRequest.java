package com.example.ragagent.manage.admin.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record KbUpsertRequest(
        @NotBlank(message = "知识库名称不能为空") @Size(max = 50, message = "名称最长50字符") String name,
        @Size(max = 500, message = "描述最长500字符") String description) {
}
