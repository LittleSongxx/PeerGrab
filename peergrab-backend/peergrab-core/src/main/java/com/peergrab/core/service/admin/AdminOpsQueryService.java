package com.peergrab.core.service.admin;

import com.peergrab.core.repository.ops.AdminOpsQueryRepository;
import com.peergrab.core.service.security.ActorRolePolicy;
import org.springframework.stereotype.Service;

import java.util.Map;

/** Read-only operational views with the same administrator authorization as other API actions. */
@Service
public class AdminOpsQueryService {
    private final AdminOpsQueryRepository repository;
    private final ActorRolePolicy roles;

    public AdminOpsQueryService(AdminOpsQueryRepository repository, ActorRolePolicy roles) {
        this.repository = repository;
        this.roles = roles;
    }

    public Map<String, Object> reconDiffs(long operatorId, int size) {
        roles.requireAdmin(operatorId);
        return repository.reconDiffs(size);
    }

    public Map<String, Object> outbox(long operatorId) {
        roles.requireAdmin(operatorId);
        return repository.outbox();
    }

    public Map<String, Object> audit(long operatorId, int size) {
        roles.requireAdmin(operatorId);
        return repository.audit(size);
    }
}
