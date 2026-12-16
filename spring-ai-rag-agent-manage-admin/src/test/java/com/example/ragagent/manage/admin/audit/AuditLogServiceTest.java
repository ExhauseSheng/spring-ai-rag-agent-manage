package com.example.ragagent.manage.admin.audit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import com.example.ragagent.manage.admin.audit.entity.AuditLog;

/**
 * 审计写入的服务级隔离（T3 口径 3 / AC6 旁路语义）。
 *
 * <p>契约：{@link AuditLogService#write} 对任何持久层异常都必须吞掉并只记日志，
 * 绝不向调用方抛出——否则批量删除会被审计故障连坐成 500。</p>
 */
class AuditLogServiceTest {

    @Test
    void writeSwallowsPersistenceFailure() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        when(mapper.insert(any(AuditLog.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        AuditLogService service = new AuditLogService(mapper);
        AuditLog entry = new AuditLog();
        entry.setEventType("KB_BATCH_DELETE");

        assertThatCode(() -> service.write(entry)).doesNotThrowAnyException();
        verify(mapper, times(1)).insert(any(AuditLog.class));
    }

    @Test
    void writeSwallowsNullEntryInsteadOfNpe() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        when(mapper.insert(org.mockito.ArgumentMatchers.<AuditLog>any())).thenThrow(new IllegalArgumentException("bad row"));
        AuditLogService service = new AuditLogService(mapper);

        assertThatCode(() -> service.write(null)).doesNotThrowAnyException();
    }

    @Test
    void writePersistsNormalEntry() {
        AuditLogMapper mapper = mock(AuditLogMapper.class);
        AuditLogService service = new AuditLogService(mapper);
        AuditLog entry = new AuditLog();
        entry.setEventType("KB_BATCH_DELETE");

        service.write(entry);

        verify(mapper, times(1)).insert(entry);
    }
}
