package com.jandilog.chat.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.MessagingException;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import org.springframework.stereotype.Component;

// 웹소켓(STOMP)으로 내보낸다. 채널 토픽 /topic/channels/{channelId}, 팀 채널 소식 /topic/teams/{teamId}/channels,
// 개인 알림 /user/queue/notifications (STOMP 사용자 이름은 회원 id).
// 내보내기가 실패해도 이미 저장한 결과는 되돌리지 않는다
@Component
public class ChatRealtimePublisher {

	public static final String NOTIFICATION_QUEUE = "/queue/notifications";

	private static final Logger log = LoggerFactory.getLogger(ChatRealtimePublisher.class);

	private final SimpMessageSendingOperations messaging;

	public ChatRealtimePublisher(SimpMessageSendingOperations messaging) {
		this.messaging = messaging;
	}

	public void toUser(long memberId, Object payload) {
		try {
			messaging.convertAndSendToUser(Long.toString(memberId), NOTIFICATION_QUEUE, payload);
		} catch (MessagingException e) {
			log.warn("개인 알림을 내보내지 못했어요. (memberId={})", memberId, e);
		}
	}

	public void toChannel(long channelId, Object payload) {
		send(channelTopic(channelId), payload);
	}

	public void toTeamChannels(long teamId, Object payload) {
		send(teamChannelsTopic(teamId), payload);
	}

	public static String channelTopic(long channelId) {
		return "/topic/channels/" + channelId;
	}

	public static String teamChannelsTopic(long teamId) {
		return "/topic/teams/" + teamId + "/channels";
	}

	private void send(String destination, Object payload) {
		try {
			messaging.convertAndSend(destination, payload);
		} catch (MessagingException e) {
			log.warn("채팅 소식을 내보내지 못했어요. (destination={})", destination, e);
		}
	}

}
