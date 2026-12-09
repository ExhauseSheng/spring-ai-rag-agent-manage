package com.example.ragagent.manage.admin.document;

import org.apache.ibatis.annotations.Mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;

@Mapper
public interface DocumentMapper extends BaseMapper<KbDocument> {
}
