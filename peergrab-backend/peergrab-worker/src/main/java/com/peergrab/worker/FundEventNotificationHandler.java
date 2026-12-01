package com.peergrab.worker;

import com.peergrab.core.repository.notify.NotificationRepository;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.shared.FundEventTexts;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 资金事件的站内消息落库 + 实时推送。MQ 消费者和 scan-only 兜底共用同一段逻辑，
 * 统一靠 notification 的 uk_msg_user 做幂等。
 */
@Component
public class FundEventNotificationHandler {

    private static final Logger log = LoggerFactory.getLogger(FundEventNotificationHandler.class);

    private final NotificationRepository notificationRepository;
    private final RealtimeNotifier notifier;
    private final SnowflakeIdGenerator idGenerator;

    public FundEventNotificationHandler(NotificationRepository notificationRepository,
                                        RealtimeNotifier notifier,
                                        SnowflakeIdGenerator idGenerator) {
        this.notificationRepository = notificationRepository;
        this.notifier = notifier;
        this.idGenerator = idGenerator;
    }

    public void onEvent(String msgKey, String tag, long errandId, long publisherId,
                        long runnerId, long amount, long commission) {
        String pubContent = FundEventTexts.publisherContent(tag, amount, commission);
        boolean publisherFresh = notificationRepository.insertIfAbsent(idGenerator.nextId(),
                msgKey + ":pub", publisherId, errandId, tag, pubContent);
        if (publisherFresh) {
            notifier.notificationArrived(publisherId, errandId, tag, pubContent);
        }
        if (runnerId > 0 && ("SETTLED".equals(tag) || "ARBITRATED".equals(tag))) {
            String runnerContent = FundEventTexts.runnerContent(tag, amount);
            boolean runnerFresh = notificationRepository.insertIfAbsent(idGenerator.nextId(),
                    msgKey + ":runner", runnerId, errandId, tag, runnerContent);
            if (runnerFresh) {
                notifier.notificationArrived(runnerId, errandId, tag, runnerContent);
            }
        }
        log.info("资金事件站内消息已处理 msgKey={} tag={} errandId={}", msgKey, tag, errandId);
    }
}
