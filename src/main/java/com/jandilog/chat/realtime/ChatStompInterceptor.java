package com.jandilog.chat.realtime;

import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;

import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;


// STOMP 인바운드 검사. 토큰 만료는 JWT 검증과 같은 시스템 시각으로 본다. CONNECT는 Authorization: Bearer <JWT>와 ACTIVE 회원, SUBSCRIBE는 지금 그 팀의 팀원·본인만.
// 클라이언트 SEND는 받지 않는다(보내기는 GraphQL). 거부하면 ERROR 프레임을 보내고 세션을 닫는다
@Component
public class ChatStompInterceptor implements ChannelInterceptor {

	static final String NOTIFICATIONS = "/user" + ChatRealtimePublisher.NOTIFICATION_QUEUE;
	private static final Pattern CHANNEL_TOPIC = Pattern.compile("/topic/channels/([1-9][0-9]{0,17})");
	private static final Pattern TEAM_CHANNELS_TOPIC = Pattern.compile("/topic/teams/([1-9][0-9]{0,17})/channels");
	private static final String BEARER = "Bearer ";

	private final JwtDecoder jwtDecoder;
	private final MemberRepository memberRepository;
	private final ChatChannelRepository channelRepository;
	private final ChatAccessService access;
	private final ChatSessionRegistry sessions;

	public ChatStompInterceptor(JwtDecoder jwtDecoder, MemberRepository memberRepository,
			ChatChannelRepository channelRepository, ChatAccessService access, ChatSessionRegistry sessions) {
		this.jwtDecoder = jwtDecoder;
		this.memberRepository = memberRepository;
		this.channelRepository = channelRepository;
		this.access = access;
		this.sessions = sessions;
	}

	@Override
	public Message<?> preSend(Message<?> message, MessageChannel channel) {
		StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
		if (accessor == null || accessor.getCommand() == null) {
			return message;
		}
		StompCommand command = accessor.getCommand();
		switch (command) {
			case CONNECT, STOMP -> connect(accessor);
			case SUBSCRIBE -> subscribe(accessor);
			case SEND -> throw denied();
			default -> {
				// UNSUBSCRIBE·DISCONNECT 등은 그대로 둔다
			}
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
		accessor.setUser(new ChatStompPrincipal(memberId, jwt.getExpiresAt()));
		sessions.bind(accessor.getSessionId(), memberId, jwt.getExpiresAt());
	}

	private void subscribe(StompHeaderAccessor accessor) {
		if (!(accessor.getUser() instanceof ChatStompPrincipal principal)
				|| !principal.expiresAt().isAfter(Instant.now())) {
			throw denied();
		}
		String destination = accessor.getDestination();
		if (destination == null) {
			throw denied();
		}
		if (NOTIFICATIONS.equals(destination)) {
			return;
		}
		Matcher channelTopic = CHANNEL_TOPIC.matcher(destination);
		if (channelTopic.matches()) {
			long channelId = Long.parseLong(channelTopic.group(1));
			boolean allowed = channelRepository.findById(channelId)
					.map(c -> access.isCurrentMember(c.getTeamId(), principal.memberId())).orElse(false);
			if (allowed) {
				return;
			}
			throw denied();
		}
		Matcher teamTopic = TEAM_CHANNELS_TOPIC.matcher(destination);
		if (teamTopic.matches() && access.isCurrentMember(Long.parseLong(teamTopic.group(1)), principal.memberId())) {
			return;
		}
		throw denied();
	}

	private static MessageDeliveryException denied() {
		return new MessageDeliveryException("권한 없음");
	}

}
