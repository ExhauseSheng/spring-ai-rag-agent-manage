package com.example.ragagent.manage.admin.chat.dto;

import jakarta.validation.constraints.NotBlank;

/** 问答入参（接口契约 #15）：会话由服务端按 用户×知识库 维度自动带入。 */
public record ChatAskRequest(@NotBlank(message = "请输入问题") String question) {
}