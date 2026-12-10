package com.jandilog.chat.realtime;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import org.springframework.stereotype.Component;

// 웹소켓(STOMP)으로 내보낸다. 채널 토픽 /topic/channels/{channelId}, 팀 채널 소식 /topic/teams/{teamId}/channels,
// 개인 알림 /user/queue/notifications (STOMP 사용자 이름은 회원 id)
@Component
public class ChatRealtimePublisher {

	public static final String NOTIFICATION_QUEUE = "/queue/notifications";

	private final ObjectProvider<SimpMessageSendingOperations> messaging;

	public ChatRealtimePublisher(ObjectProvider<SimpMessageSendingOperations> messaging) {
		this.messaging = messaging;
	}

	public void toUser(long memberId, Object payload) {
		messaging.ifAvailable(m -> m.convertAndSendToUser(Long.toString(memberId), NOTIFICATION_QUEUE, payload));
	}

	public void toChannel(long channelId, Object payload) {
		messaging.ifAvailable(m -> m.convertAndSend(channelTopic(channelId), payload));
	}

	public void toTeamChannels(long teamId, Object payload) {
		messaging.ifAvailable(m -> m.convertAndSend(teamChannelsTopic(teamId), payload));
	}

	public static String channelTopic(long channelId) {
		return "/topic/channels/" + channelId;
	}

	public static String teamChannelsTopic(long teamId) {
		return "/topic/teams/" + teamId + "/channels";
	}

}
