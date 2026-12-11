package com.jandilog.member.service;

// 기존 회원이 GitHub 로그인으로 아이디·닉네임을 갱신했다. 로그인 트랜잭션이 커밋된 뒤에 받는다
public record MemberLoggedInEvent(long memberId) {
}
