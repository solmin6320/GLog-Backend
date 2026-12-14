package com.jandilog.member.service;

// 이용 정지가 커밋되면 그 회원의 실시간 연결을 닫는다 (기능명세서 9장 '회원 관리')
public record MemberSuspendedEvent(long memberId) {
}
