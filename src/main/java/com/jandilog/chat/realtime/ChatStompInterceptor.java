package com.jandilog.chat.realtime;

import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;

import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;


// STOMP 인바운드 검사. 토큰 만료는 JWT 검증과 같은 시스템 시각으로 본다. CONNECT는 Authorization: Bearer <JWT>와 ACTIVE 회원, SUBSCRIBE는 ACTIVE 회원이고 지금 그 팀의 팀원·본인만.
// 받는 명령은 CONNECT·STOMP·SUBSCRIBE·UNSUBSCRIBE·DISCONNECT·하트비트뿐이다. SEND·MESSAGE 등은 거부한다(보내기는 GraphQL, C-01).
// 세션당 구독은 상한까지, 같은 목적지·같은 구독 id는 두 번 받지 않는다 (S2-C01, C-03). 거부하면 ERROR 프레임을 보내고 세션을 닫는다
@Component
public class ChatStompInterceptor implements ChannelInterceptor {

	static final String NOTIFICATIONS = "/user" + ChatRealtimePublisher.NOTIFICATION_QUEUE;
	private static final Pattern CHANNEL_TOPIC = Pattern.compile("/topic/channels/([1-9][0-9]{0,17})");
	private static final Pattern TEAM_CHANNELS_TOPIC = Pattern.compile("/topic/teams/([1-9][0-9]{0,17})/channels");
	private static final String BEARER = "Bearer ";
	static final String DENIED_MESSAGE = "권한 없음";

	private final JwtDecoder jwtDecoder;
	private final MemberRepository memberRepository;
	private final ChatAccessService access;
	private final ChatSessionRegistry sessions;

	public ChatStompInterceptor(JwtDecoder jwtDecoder, MemberRepository memberRepository,
			ChatAccessService access, ChatSessionRegistry sessions) {
		this.jwtDecoder = jwtDecoder;
		this.memberRepository = memberRepository;
		this.access = access;
		this.sessions = sessions;
	}

	@Override
	public Message<?> preSend(Message<?> message, MessageChannel channel) {
		StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
		if (accessor == null) {
			return message;
		}
		StompCommand command = accessor.getCommand();
		if (command == null) {
			if (accessor.getMessageType() == SimpMessageType.HEARTBEAT) {
				return message;
			}
			throw denied();
		}
		switch (command) {
			case CONNECT, STOMP -> connect(accessor);
			case SUBSCRIBE -> subscribe(accessor);
			case UNSUBSCRIBE -> sessions.removeSubscription(accessor.getSessionId(), accessor.getSubscriptionId());
			case DISCONNECT -> {
				// 세션 종료는 그대로 둔다
			}
			default -> throw denied();
		}
		return message;
	}

	private void connect(StompHeaderAccessor accessor) {
		String header = accessor.getFirstNativeHeader("Authorization");
		if (header == null || !header.startsWith(BEARER)) {
			throw denied();
		}
		Jwt jwt;
		long memberId;
		try {
			jwt = jwtDecoder.decode(header.substring(BEARER.length()).strip());
			memberId = Long.parseLong(jwt.getSubject());
		} catch (JwtException | NumberFormatException e) {
			throw denied();
		}
		boolean active = memberRepository.findById(memberId)
				.map(member -> member.getStatus() == MemberStatus.ACTIVE).orElse(false);
		if (!active || jwt.getExpiresAt() == null) {
			throw denied();
		}
		if (!sessions.bind(accessor.getSessionId(), memberId, jwt.getExpiresAt())) {
			throw denied();
		}
		accessor.setUser(new ChatStompPrincipal(memberId, jwt.getExpiresAt()));
	}

	private void subscribe(StompHeaderAccessor accessor) {
		if (!(accessor.getUser() instanceof ChatStompPrincipal principal)
				|| !principal.expiresAt().isAfter(Instant.now())) {
			throw denied();
		}
		String destination = accessor.getDestination();
		String subscriptionId = accessor.getSubscriptionId();
		if (destination == null || subscriptionId == null) {
			throw denied();
		}
		Matcher channelTopic = CHANNEL_TOPIC.matcher(destination);
		Matcher teamTopic = TEAM_CHANNELS_TOPIC.matcher(destination);
		boolean notifications = NOTIFICATIONS.equals(destination);
		if (!notifications && !channelTopic.matches() && !teamTopic.matches()) {
			throw denied();
		}
		// DB 조회 전에 중복·상한을 센다. 거부되면 세션이 닫혀 기록도 함께 지워진다
		if (!sessions.addSubscription(accessor.getSessionId(), subscriptionId, destination)) {
			throw denied();
		}
		long memberId = principal.memberId();
		// 채널·팀 구독 검사는 회원이 ACTIVE인지도 함께 본다. 정지 뒤 새 구독은 받지 않는다 (기능명세서 9장 '회원 관리')
		boolean allowed = (notifications && memberRepository.existsByIdAndStatus(memberId, MemberStatus.ACTIVE))
				|| (channelTopic.matches() && access.isCurrentChannelMember(Long.parseLong(channelTopic.group(1)), memberId))
				|| (teamTopic.matches() && access.isCurrentMember(Long.parseLong(teamTopic.group(1)), memberId));
		if (!allowed) {
			throw denied();
		}
	}

	private static MessageDeliveryException denied() {
		return new MessageDeliveryException(DENIED_MESSAGE);
	}

}
