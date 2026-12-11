package com.jandilog.chat.realtime;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.http.server.ServerHttpRequest;

// 웹소켓 연결의 실제 접속 IP (2026-12-12 사용자 결정, C-14·S2-C15).
// 직접 붙은 주소가 내부 주소(같은 Docker 네트워크의 Caddy, 루프백)일 때만 X-Forwarded-For를 믿고 그 맨 뒤 값을 쓴다.
// 운영은 앱 포트를 밖에 열지 않아 Caddy만 붙고, Caddy는 trusted_proxies가 없으면 받은 X-Forwarded-For를 버리고 접속 IP로 채운다
final class ChatClientIp {

	static final String FORWARDED_FOR = "X-Forwarded-For";
	private static final Pattern IP_LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
	static final String UNKNOWN = "unknown";

	private ChatClientIp() {
	}

	static String of(ServerHttpRequest request) {
		InetSocketAddress remote = request.getRemoteAddress();
		InetAddress address = remote == null ? null : remote.getAddress();
		String direct = address == null ? UNKNOWN : address.getHostAddress().toLowerCase(Locale.ROOT);
		if (address == null || !isInternal(address)) {
			return direct;
		}
		String forwarded = lastForwarded(request.getHeaders().get(FORWARDED_FOR));
		return forwarded == null ? direct : forwarded;
	}

	// 여러 줄·여러 값이면 맨 뒤(바로 앞 프록시가 붙인 값). IP 글자만 받는다
	static String lastForwarded(List<String> headers) {
		if (headers == null || headers.isEmpty()) {
			return null;
		}
		String header = headers.get(headers.size() - 1);
		if (header == null) {
			return null;
		}
		String last = header.substring(header.lastIndexOf(',') + 1).strip();
		return IP_LITERAL.matcher(last).matches() ? last.toLowerCase(Locale.ROOT) : null;
	}

	// 루프백, 사설 IPv4(10/8, 172.16/12, 192.168/16), IPv6 고유 로컬(fc00::/7)
	static boolean isInternal(InetAddress address) {
		if (address.isLoopbackAddress() || address.isSiteLocalAddress()) {
			return true;
		}
		return address instanceof Inet6Address && (address.getAddress()[0] & 0xFE) == 0xFC;
	}

}
