package com.jandilog.chat.realtime;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler;

import com.jandilog.common.config.AuthProperties;

// 팀 채팅 STOMP 웹소켓 (기능명세서 12장 구현 결정 '실시간'). 엔드포인트 /ws(SockJS 없음), 단일 서버용 simple broker.
// 허용 Origin은 WEB_BASE_URL. 앱은 Origin 헤더가 없어 해당 없음. 인증은 CONNECT에서 한다
@Configuration
@EnableWebSocketMessageBroker
public class ChatWebSocketConfig implements WebSocketMessageBrokerConfigurer {

	// 클라이언트는 CONNECT·SUBSCRIBE만 보낸다
	private static final int MESSAGE_SIZE_LIMIT = 16 * 1024;

	private final AuthProperties authProperties;
	private final ChatStompInterceptor interceptor;
	private final ChatSessionRegistry sessions;

	public ChatWebSocketConfig(AuthProperties authProperties, ChatStompInterceptor interceptor,
			ChatSessionRegistry sessions) {
		this.authProperties = authProperties;
		this.interceptor = interceptor;
		this.sessions = sessions;
	}

	@Override
	public void registerStompEndpoints(StompEndpointRegistry registry) {
		URI web = URI.create(authProperties.webBaseUrl());
		registry.addEndpoint("/ws").setAllowedOrigins(web.getScheme() + "://" + web.getAuthority());
		registry.setErrorHandler(new DeniedErrorHandler());
	}

	@Override
	public void configureMessageBroker(MessageBrokerRegistry registry) {
		registry.enableSimpleBroker("/topic", "/queue");
		registry.setApplicationDestinationPrefixes("/app");
		registry.setUserDestinationPrefix("/user");
		// 생성 → 답글 수 변화처럼 같은 세션에 보낸 소식의 순서를 지킨다
		registry.setPreservePublishOrder(true);
	}

	@Override
	public void configureClientInboundChannel(ChannelRegistration registration) {
		registration.interceptors(interceptor);
	}

	@Override
	public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
		registration.setMessageSizeLimit(MESSAGE_SIZE_LIMIT);
		registration.addDecoratorFactory(handler -> new WebSocketHandlerDecorator(handler) {

			@Override
			public void afterConnectionEstablished(WebSocketSession session) throws Exception {
				sessions.opened(session);
				super.afterConnectionEstablished(session);
			}

			@Override
			public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
				sessions.closed(session.getId());
				super.afterConnectionClosed(session, status);
			}

		});
	}

	// 거부 사유와 내부 정보를 싣지 않고 같은 문구의 ERROR 프레임을 보낸다 (E-52)
	static final class DeniedErrorHandler extends StompSubProtocolErrorHandler {

		@Override
		public Message<byte[]> handleClientMessageProcessingError(Message<byte[]> clientMessage, Throwable ex) {
			StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.ERROR);
			accessor.setMessage("FORBIDDEN");
			accessor.setLeaveMutable(true);
			MessageHeaders headers = accessor.getMessageHeaders();
			return MessageBuilder.createMessage("권한이 없어요.".getBytes(StandardCharsets.UTF_8), headers);
		}

	}

}
