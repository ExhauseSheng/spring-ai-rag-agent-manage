package com.example.ragagent.manage.admin.user.dto;

/**
 * 重置密码响应（SEC-03）：新密码仅在本次响应返回一次，由管理员转交用户；
 * 服务端只存 BCrypt 哈希，不再保留明文。
 */
public record ResetPasswordResponse(String password) {
}