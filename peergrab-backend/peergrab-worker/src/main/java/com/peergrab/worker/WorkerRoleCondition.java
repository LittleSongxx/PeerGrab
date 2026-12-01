package com.peergrab.worker;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

public class WorkerRoleCondition extends SpringBootCondition {
    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String role = (String) metadata.getAnnotationAttributes(WorkerRole.class.getName()).get("value");
        boolean enabled = context.getEnvironment().getProperty(
                "peergrab.worker.roles." + role, Boolean.class, true);
        return new ConditionOutcome(enabled, "worker role " + role + "=" + enabled);
    }
}
