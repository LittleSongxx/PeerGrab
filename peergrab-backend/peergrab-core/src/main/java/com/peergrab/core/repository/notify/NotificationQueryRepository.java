package com.peergrab.core.repository.notify;

import com.peergrab.core.model.notify.NotificationView;

import java.time.Instant;
import java.util.List;

/** 站内消息读端口。消费落库在 NotificationRepository，读取在这里 */
public interface NotificationQueryRepository {

    List<NotificationView> list(long userId, int page, int size);

    int unreadCount(long userId);


}
