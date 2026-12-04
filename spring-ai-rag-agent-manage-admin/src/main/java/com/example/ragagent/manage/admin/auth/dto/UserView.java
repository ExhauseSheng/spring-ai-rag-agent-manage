package com.example.ragagent.manage.admin.auth.dto;

import com.example.ragagent.manage.admin.user.entity.SysUser;

public record UserView(Long id, String username, String nickname, String role, Integer status) {

    public static UserView from(SysUser user) {
        return new UserView(user.getId(), user.getUsername(), user.getNickname(), user.getRole(), user.getStatus());
    }
}
