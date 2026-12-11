package com.jandilog.chat.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;

// 웹소켓 연결의 접속 IP: 내부 주소(Caddy)에서 온 연결만 X-Forwarded-For 맨 뒤 값을 믿는다 (C-14·S2-C15)
class ChatClientIpTest {

	@Test
	void 바깥_주소에서_바로_온_연결은_X_Forwarded_For를_무시한다() throws Exception {
		assertThat(ChatClientIp.of(request("203.0.113.5", "198.51.100.9"))).isEqualTo("203.0.113.5");
	}

	@Test
	void 내부_주소에서_온_연결은_X_Forwarded_For_맨_뒤_값을_쓴다() throws Exception {
		assertThat(ChatClientIp.of(request("172.18.0.3", "198.51.100.9"))).isEqualTo("198.51.100.9");
		assertThat(ChatClientIp.of(request("127.0.0.1", "1.1.1.1, 198.51.100.9"))).isEqualTo("198.51.100.9");
		assertThat(ChatClientIp.of(request("10.0.0.2", "2001:DB8::1"))).isEqualTo("2001:db8::1");
	}

	@Test
	void 내부_주소라도_헤더가_없거나_IP가_아니면_직접_주소를_쓴다() throws Exception {
		assertThat(ChatClientIp.of(request("172.18.0.3", null))).isEqualTo("172.18.0.3");
		assertThat(ChatClientIp.of(request("172.18.0.3", "evil.example"))).isEqualTo("172.18.0.3");
		assertThat(ChatClientIp.of(request("172.18.0.3", "198.51.100.9, "))).isEqualTo("172.18.0.3");
	}

	@Test
	void 내부_주소는_루프백_사설_IPv4_IPv6_고유_로컬이다() throws Exception {
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("127.0.0.1"))).isTrue();
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("::1"))).isTrue();
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("192.168.1.1"))).isTrue();
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("fd00::1"))).isTrue();
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("172.32.0.1"))).isFalse();
		assertThat(ChatClientIp.isInternal(InetAddress.getByName("2001:db8::1"))).isFalse();
	}

	@Test
	void 연결마다_Tomcat_보내기_시간과_닫기_대기_시간을_줄인다() {
		WebSocketSession session = mock(WebSocketSession.class,
				withSettings().extraInterfaces(NativeWebSocketSession.class));
		jakarta.websocket.Session tomcat = mock(jakarta.websocket.Session.class);
		Map<String, Object> properties = new HashMap<>();
		when(tomcat.getUserProperties()).thenReturn(properties);
		when(((NativeWebSocketSession) session).getNativeSession(jakarta.websocket.Session.class)).thenReturn(tomcat);

		ChatWebSocketConfig.limitTomcatTimeouts(session);

		assertThat(properties).containsEntry(ChatWebSocketConfig.BLOCKING_SEND_TIMEOUT, 10_000L)
				.containsEntry(ChatWebSocketConfig.SESSION_CLOSE_TIMEOUT, 3_000L);
	}

	private static ServerHttpRequest request(String remote, String forwardedFor) throws Exception {
		ServerHttpRequest request = mock(ServerHttpRequest.class);
		when(request.getRemoteAddress()).thenReturn(new InetSocketAddress(InetAddress.getByName(remote), 40000));
		HttpHeaders headers = new HttpHeaders();
		if (forwardedFor != null) {
			headers.add(ChatClientIp.FORWARDED_FOR, forwardedFor);
		}
		when(request.getHeaders()).thenReturn(headers);
		return request;
	}

}
