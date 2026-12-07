package com.jandilog.profile.dto;

// 프로필 잔디 상태 (PR-01 ⑦ 자리 표시). 여러 조건이 겹치면 위에서부터 하나만 낸다:
// IDENTITY_MISMATCH > NOT_LOADED > CONTRIBUTIONS_HIDDEN > OK
public enum ProfileGrassStatus {
	// 잔디를 불러옴
	OK,
	// 캐시가 없음 (E-32)
	NOT_LOADED,
	// 최근 잔디 조회가 GitHub 아이디 변경으로 실패함 (E-08)
	IDENTITY_MISMATCH,
	// 지난 주 월요일~오늘 기여 합 0인데 이번 주 기록글이 있음 (E-39, 주간 활동 배너와 같은 기준)
	CONTRIBUTIONS_HIDDEN
}
