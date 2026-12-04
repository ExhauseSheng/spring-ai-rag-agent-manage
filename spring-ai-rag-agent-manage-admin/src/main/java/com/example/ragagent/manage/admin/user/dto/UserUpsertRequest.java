package com.example.ragagent.manage.admin.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record UserUpsertRequest(
        @NotBlank(message = "用户名不能为空") @Size(min = 3, max = 64, message = "用户名至少3个字符") String username,
        @Size(min = 6, max = 64, message = "密码至少6个字符") String password,
        @Size(max = 64, message = "昵称最长64字符") String nickname,
        @Pattern(regexp = "ADMIN|USER", message = "角色只能是 ADMIN 或 USER") String role) {
}
