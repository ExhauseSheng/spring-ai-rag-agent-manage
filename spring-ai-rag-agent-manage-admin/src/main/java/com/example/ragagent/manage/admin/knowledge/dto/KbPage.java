package com.example.ragagent.manage.admin.knowledge.dto;

import java.util.List;

/**
 * 知识库分页视图（MP Page 形态：records / current / size / total）。
 *
 * <p><b>total/size/current 必须是 int</b>：全局 Jackson 把 Long/long 序列化为字符串，
 * 直接返回 {@code com.baomidou.mybatisplus.extension.plugins.pagination.Page}
 * 会让前端拿到字符串分页参数（M2-007/008 教训），故这里显式转换。</p>
 */
public record KbPage(
        int total,
        int size,
        int current,
        List<KbView> records) {
}