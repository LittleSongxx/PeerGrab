package com.peergrab.core.model.errand;

import java.time.Instant;

public record ErrandStatusChange(Instant time, String from, String to, int round, long operatorId) {}
