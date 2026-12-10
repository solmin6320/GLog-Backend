package com.jandilog.chat.realtime;

import java.security.Principal;
import java.time.Instant;

// STOMP 세션의 로그인 회원. 이름은 회원 id(개인 알림 /user/queue/notifications의 대상), expiresAt은 JWT 만료 시각
public record ChatStompPrincipal(long memberId, Instant expiresAt) implements Principal {

	@Override
	public String getName() {
		return Long.toString(memberId);
	}

}
