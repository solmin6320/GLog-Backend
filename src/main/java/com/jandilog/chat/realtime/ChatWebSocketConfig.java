package com.jandilog.chat.realtime;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler;

import com.jandilog.common.config.AuthProperties;

// 팀 채팅 STOMP 웹소켓 (기능명세서 12장 구현 결정 '실시간'). 엔드포인트 /ws(SockJS 없음), 단일 서버용 simple broker.
// 허용 Origin은 WEB_BASE_URL. 앱은 Origin 헤더가 없어 해당 없음. 인증은 CONNECT에서 한다
@Configuration
@EnableWebSocketMessageBroker
public class ChatWebSocketConfig implements WebSocketMessageBrokerConfigurer {

	// 클라이언트는 CONNECT·SUBSCRIBE만 보낸다
	private static final int MESSAGE_SIZE_LIMIT = 16 * 1024;
	// 서버가 보내는 소식 하나는 본문 4000자(UTF-8 최대 16KB)와 JSON 이스케이프를 더해도 약 32KB. 느린 연결에 쌓이는 몫을 그 4배로 묶는다
	private static final int SEND_BUFFER_SIZE_LIMIT = 128 * 1024;
	private static final int SEND_TIME_LIMIT_MILLIS = 10_000;
	private static final String REJECTED = ChatWebSocketConfig.class.getName() + ".rejected";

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
		registry.addEndpoint("/ws").setAllowedOrigins(web.getScheme() + "://" + web.getAuthority())
				.addInterceptors(new CapacityHandshakeInterceptor(sessions));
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
		registration.setSendBufferSizeLimit(SEND_BUFFER_SIZE_LIMIT);
		registration.setSendTimeLimit(SEND_TIME_LIMIT_MILLIS);
		registration.setTimeToFirstMessage((int) ChatSessionRegistry.CONNECT_DEADLINE.toMillis());
		registration.addDecoratorFactory(handler -> new WebSocketHandlerDecorator(handler) {

			@Override
			public void afterConnectionEstablished(WebSocketSession session) throws Exception {
				// 서버 전체 상한을 넘으면 STOMP 처리 전에 닫는다
				if (!sessions.opened(session)) {
					session.getAttributes().put(REJECTED, Boolean.TRUE);
					session.close(CloseStatus.SERVICE_OVERLOAD);
					return;
				}
				super.afterConnectionEstablished(session);
			}

			@Override
			public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
				sessions.closed(session.getId());
				if (!session.getAttributes().containsKey(REJECTED)) {
					super.afterConnectionClosed(session, status);
				}
			}

		});
	}

	// 서버 전체 연결 상한에 닿았으면 업그레이드 전에 503으로 거부한다. 정확한 상한은 연결 뒤 다시 센다
	static final class CapacityHandshakeInterceptor implements HandshakeInterceptor {

		private final ChatSessionRegistry sessions;

		CapacityHandshakeInterceptor(ChatSessionRegistry sessions) {
			this.sessions = sessions;
		}

		@Override
		public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
				Map<String, Object> attributes) {
			if (sessions.isFull()) {
				response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
				return false;
			}
			return true;
		}

		@Override
		public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
				Exception exception) {
			// 할 일 없음
		}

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
