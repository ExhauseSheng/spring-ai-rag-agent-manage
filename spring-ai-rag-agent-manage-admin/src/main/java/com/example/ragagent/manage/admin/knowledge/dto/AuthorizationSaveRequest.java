package com.example.ragagent.manage.admin.knowledge.dto;

import java.util.List;

public record AuthorizationSaveRequest(List<Long> userIds) {
}
