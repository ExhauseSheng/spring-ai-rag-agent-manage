package com.example.ragagent.manage.admin.auth.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 登录请求体。
 *
 * <p>captchaId / captchaCode 仅做长度约束、不做 @NotBlank：
 * 验证码开关关闭时旧请求体 {username,password} 必须仍可登录；
 * 开关开启时由 AuthService 校验必填（缺失返回 400「请输入验证码」）。</p>
 */
public record LoginRequest(@NotBlank(message = "用户名不能为空")
                           @Size(max = 64, message = "用户名过长") String username,
                           @NotBlank(message = "密码不能为空")
                           @Size(max = 128, message = "密码过长") String password,
                           @Size(max = 64, message = "验证码标识过长") String captchaId,
                           @Size(max = 8, message = "验证码过长") String captchaCode) {
}
