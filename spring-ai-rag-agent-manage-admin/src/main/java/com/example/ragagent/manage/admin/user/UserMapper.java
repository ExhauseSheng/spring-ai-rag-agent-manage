package com.example.ragagent.manage.admin.user;

import org.apache.ibatis.annotations.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

@Mapper
public interface UserMapper extends BaseMapper<SysUser> {
}
