package com.peergrab.core.model.notify;

import java.time.Instant;

public record NotificationView(long id, long errandId, String type, String content, Instant time, boolean read) {}
