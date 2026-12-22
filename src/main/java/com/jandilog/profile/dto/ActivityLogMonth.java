package com.jandilog.profile.dto;

// 활동 내역 그래프의 한 달(yyyy-MM, KST). 이번 달은 오늘까지다.
// contributionCount는 잔디 캐시에 있는 날의 합이고 아는 날이 하나도 없으면 null, unknownDays는 캐시에 없는 날 수(오늘 포함)
public record ActivityLogMonth(String month, Integer contributionCount, int unknownDays, int recordCount,
		int commentCount) {
}
