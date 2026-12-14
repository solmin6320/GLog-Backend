package com.jandilog.common.security;

// 권한 문자열. ACTIVE 회원은 MEMBER를 받고 관리자는 ADMIN을 더 받는다. 이용 정지 계정은 SUSPENDED만 받아 me만 쓴다
public final class Authorities {

	public static final String MEMBER = "ROLE_MEMBER";
	public static final String ADMIN = "ROLE_ADMIN";
	public static final String SUSPENDED = "ROLE_SUSPENDED";

	private Authorities() {
	}

}
