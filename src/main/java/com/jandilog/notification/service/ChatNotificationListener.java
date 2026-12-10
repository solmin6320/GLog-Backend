package com.jandilog.notification.service;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.notification.dto.NotificationPush;

// 채팅 메시지가 저장되면 알림을 만들고 받는 사람마다 /user/queue/notifications 로 보낸다 (DB명세서 4-7)
@Component
public class ChatNotificationListener {

	private static final Logger log = LoggerFactory.getLogger(ChatNotificationListener.class);

	private final NotificationService notificationService;
	private final ChatRealtimePublisher publisher;

	public ChatNotificationListener(NotificationService notificationService, ChatRealtimePublisher publisher) {
		this.notificationService = notificationService;
		this.publisher = publisher;
	}

	// 트랜잭션 안에서 발행되면 커밋 뒤에, 밖이면 바로 처리한다. 알림 실패가 메시지 보내기를 실패로 만들지 않게 기록만 한다
	@TransactionalEventListener(fallbackExecution = true)
	public void onChatMessageCreated(ChatMessageCreatedEvent event) {
		Map<Long, NotificationPush> pushes;
		try {
			pushes = notificationService.toPushes(notificationService.createFor(event));
		} catch (RuntimeException e) {
			log.error("채팅 알림을 만들지 못했어요. (channelId={}, messageId={})", event.channelId(), event.messageId(), e);
			return;
		}
		pushes.forEach((memberId, push) -> {
			try {
				publisher.toUser(memberId, push);
			} catch (RuntimeException e) {
				log.warn("알림을 실시간으로 보내지 못했어요. (memberId={})", memberId, e);
			}
		});
	}

}
