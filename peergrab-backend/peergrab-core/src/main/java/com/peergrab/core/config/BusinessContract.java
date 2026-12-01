package com.peergrab.core.config;

import org.springframework.core.env.Environment;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** Only shared business/protocol semantics, never credentials or process resource budgets. */
public final class BusinessContract {
    private BusinessContract() {}
    public static final List<String> KEYS = List.of(
            "peergrab.runtime-contract.version",
            "peergrab.settle.commission-rate", "peergrab.settle.auto-settle-seconds",
            "peergrab.timeout.confirm-seconds", "peergrab.timeout.max-transfer-rounds",
            "peergrab.credit.max-ongoing", "peergrab.credit.min-score",
            "peergrab.identity.verification.require-approved-runner",
            "peergrab.candidate.store", "peergrab.cache.shards",
            "peergrab.mq.enabled", "peergrab.mq.topic.confirm-timeout",
            "peergrab.mq.topic.auto-settle", "peergrab.mq.topic.cache-evict",
            "peergrab.mq.topic.fund-event");

    public static String fingerprint(Environment environment) {
        StringBuilder canonical = new StringBuilder();
        for (String key : KEYS) {
            String value = environment.getRequiredProperty(key).trim();
            if (value.matches("-?\\d+(\\.\\d+)?")) value = new BigDecimal(value).stripTrailingZeros().toPlainString();
            canonical.append(key).append('=').append(value).append('\n');
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
