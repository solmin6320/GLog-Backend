package com.jandilog.member.domain;

// member.status CHECK와 1:1 (DB명세서 1-1). 가입 승인제 폐지로 승인 대기·거절을 뺐고(V9), 이용 정지를 더했다(V10)
public enum MemberStatus {
	ACTIVE,
	// 관리자가 풀 때까지 me만 쓸 수 있다 (기능명세서 9장 '회원 관리')
	SUSPENDED
}