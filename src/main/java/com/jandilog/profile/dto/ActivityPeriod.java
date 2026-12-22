package com.jandilog.profile.dto;

// 활동 내역 그래프 기간 (기능명세서 8장). 경계는 서버가 KST로 정한다
public enum ActivityPeriod {
	// 이번 주 월~일
	THIS_WEEK,
	// 이번 달 1일~말일
	THIS_MONTH,
	// 올해 1월 1일~오늘. 달별 합계로 낸다 (2026-12-22 사용자 결정)
	THIS_YEAR
}
