package com.jandilog.chat.realtime;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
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
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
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
	// 서버가 보내는 소식 하나는 본문 4000자(UTF-8 최대 16KB)와 JSON 이스케이프, 첨부 4개의 보기·내려받기 주소(약 16KB)를 더해도 약 48KB.
	// 느린 연결에 쌓이는 몫을 그 2배 남짓으로 묶는다
	private static final int SEND_BUFFER_SIZE_LIMIT = 128 * 1024;
	private static final int SEND_TIME_LIMIT_MILLIS = 10_000;
	// 프레임 하나를 막힌 채 쓰는 시간 상한(Tomcat 기본 20초). 넘으면 Tomcat이 쓰기를 끝내고 그 세션만 닫힌다 (C-13).
	// 보내기 스레드가 모두 느린 세션에 막히면 Spring의 버퍼·시간 검사를 할 스레드가 없어 여기서 지킨다
	static final String BLOCKING_SEND_TIMEOUT = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT";
	// 서버가 닫은 뒤 클라이언트의 close 응답을 기다리는 시간(Tomcat 기본 30초). 응답하지 않는 클라이언트가 그동안
	// 계속 보내는 데이터를 서버가 읽어 버리지 않게 줄인다 (C-15·S2-C16)
	static final String SESSION_CLOSE_TIMEOUT = "org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT";
	static final long SESSION_CLOSE_TIMEOUT_MILLIS = 3_000;
	// 보내기 스레드 수(Spring 기본 2×vCPU, t3.small에서 4). 느린 세션 하나가 스레드 하나를 최대 10초 붙잡는다.
	// 회원 한 명의 연결은 10개라 여섯 명의 연결이 다 느려도 4개가 남게 64로 둔다 (C-13, IP당 200개로 올리며 늘림 12-31)
	static final int OUTBOUND_THREADS = 64;
	// 서버가 10초마다 하트비트를 보내 화면이 조용히 끊긴 연결을 알아챈다.
	// 받는 쪽은 0: 뒤로 간 브라우저 탭은 타이머가 1분에 한 번까지 느려져, 요구하면 멀쩡한 연결이 닫힌다
	static final long[] HEARTBEAT_MILLIS = {10_000, 0};
	private static final String REJECTED = ChatWebSocketConfig.class.getName() + ".rejected";
	static final String CLIENT_IP = ChatWebSocketConfig.class.getName() + ".clientIp";

	private final AuthProperties authProperties;
	private final ChatStompInterceptor interceptor;
	private final ChatSessionRegistry sessions;
	private final TaskScheduler heartbeatScheduler;

	public ChatWebSocketConfig(AuthProperties authProperties, ChatStompInterceptor interceptor,
			ChatSessionRegistry sessions,
			@Lazy @Qualifier("messageBrokerTaskScheduler") TaskScheduler heartbeatScheduler) {
		this.authProperties = authProperties;
		this.interceptor = interceptor;
		this.sessions = sessions;
		this.heartbeatScheduler = heartbeatScheduler;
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
		registry.enableSimpleBroker("/topic", "/queue").setTaskScheduler(heartbeatScheduler)
				.setHeartbeatValue(HEARTBEAT_MILLIS);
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
	public void configureClientOutboundChannel(ChannelRegistration registration) {
		registration.taskExecutor().corePoolSize(OUTBOUND_THREADS).maxPoolSize(OUTBOUND_THREADS);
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
				// 연결 상한(서버 전체·IP당)을 넘으면 STOMP 처리 전에 닫는다
				Object clientIp = session.getAttributes().get(CLIENT_IP);
				if (!sessions.opened(session, clientIp instanceof String ip ? ip : ChatClientIp.UNKNOWN)) {
					session.getAttributes().put(REJECTED, Boolean.TRUE);
					session.close(CloseStatus.SERVICE_OVERLOAD);
					return;
				}
				limitTomcatTimeouts(session);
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

	static void limitTomcatTimeouts(WebSocketSession session) {
		if (session instanceof NativeWebSocketSession nativeSession) {
			jakarta.websocket.Session tomcat = nativeSession.getNativeSession(jakarta.websocket.Session.class);
			if (tomcat != null) {
				tomcat.getUserProperties().put(BLOCKING_SEND_TIMEOUT, (long) SEND_TIME_LIMIT_MILLIS);
				tomcat.getUserProperties().put(SESSION_CLOSE_TIMEOUT, SESSION_CLOSE_TIMEOUT_MILLIS);
			}
		}
	}

	// 연결 상한에 닿았으면 업그레이드 전에 503으로 거부한다. 정확한 상한은 연결 뒤 다시 센다
	static final class CapacityHandshakeInterceptor implements HandshakeInterceptor {

		private final ChatSessionRegistry sessions;

		CapacityHandshakeInterceptor(ChatSessionRegistry sessions) {
			this.sessions = sessions;
		}

		@Override
		public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
				Map<String, Object> attributes) {
			String clientIp = ChatClientIp.of(request);
			if (!sessions.canAccept(clientIp)) {
				response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
				return false;
			}
			attributes.put(CLIENT_IP, clientIp);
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
