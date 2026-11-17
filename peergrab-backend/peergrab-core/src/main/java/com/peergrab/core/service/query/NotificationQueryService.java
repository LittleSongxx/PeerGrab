package com.peergrab.core.service.query;

import com.peergrab.core.model.notify.NotificationView;

import com.peergrab.core.repository.notify.NotificationQueryRepository;
import com.peergrab.core.repository.notify.NotificationRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/** 站内消息查询：列表 + 未读数 */
@Service
public class NotificationQueryService {

    private final NotificationQueryRepository queryPort;
    private final NotificationRepository repository;

    public NotificationQueryService(NotificationQueryRepository queryPort, NotificationRepository repository) {
        this.queryPort = queryPort;
        this.repository = repository;
    }

    public List<NotificationView> list(long userId, int page, int size) {
        return queryPort.list(userId, Math.max(page, 0), Math.min(Math.max(size, 1), 50));
    }

    public int unread(long userId) {
        return queryPort.unreadCount(userId);
    }

    public void markRead(long userId, long notificationId) {
        repository.markRead(userId, notificationId);
    }
}
