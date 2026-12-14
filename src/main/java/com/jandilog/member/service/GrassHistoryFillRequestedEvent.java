package com.jandilog.member.service;

// 로그인한 회원의 프로필 잔디 전체 이력 캐시를 채울 때 낸다. 로그인 트랜잭션이 커밋된 뒤에 받는다
public record GrassHistoryFillRequestedEvent(long memberId, Long githubId, String githubLogin) {
}
