package com.peergrab.worker;

import org.springframework.context.annotation.Conditional;
import java.lang.annotation.*;

/** Independently enable critical, delivery, or maintenance work in this JVM. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Conditional(WorkerRoleCondition.class)
public @interface WorkerRole {
    String value();
}
