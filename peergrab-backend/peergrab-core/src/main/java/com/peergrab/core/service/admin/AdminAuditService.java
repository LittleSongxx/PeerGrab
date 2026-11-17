package com.peergrab.core.service.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.peergrab.core.repository.ops.AdminAuditRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 后台操作审计。审计失败不回滚业务动作，但必须留下 ERROR 日志并可被指标/告警发现；
 * 这比“为了审计把已成功的审核/提现动作回滚”更符合当前最小运营后台的边界。
 */
@Service
public class AdminAuditService {

    private static final Logger log = LoggerFactory.getLogger(AdminAuditService.class);

    private final AdminAuditRepository audit;
    private final ObjectMapper objectMapper;

    public AdminAuditService(AdminAuditRepository audit, ObjectMapper objectMapper) {
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    public void record(long adminId, String action, String targetType, long targetId, Map<String, Object> detail) {
        try {
            String json = detail == null ? null : objectMapper.writeValueAsString(detail);
            audit.record(adminId, action, targetType, targetId, json);
        } catch (JsonProcessingException e) {
            log.error("后台审计详情序列化失败 admin={} action={} target={}:{}", adminId, action, targetType, targetId, e);
        } catch (RuntimeException e) {
            log.error("后台审计写入失败 admin={} action={} target={}:{}", adminId, action, targetType, targetId, e);
        }
    }
}
