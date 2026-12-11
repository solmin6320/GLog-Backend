package com.jandilog.judgment.domain;

import java.time.LocalDate;

// 잔디 조회 한도(62일). 판정은 그 주 월요일부터 오늘까지를 한 번에 불러오므로, 월요일이 한도 밖이면 그 주는 판정할 수 없다 (Q-15·Q-16)
public final class GrassLookupLimit {

	// GitHub 쿼리 비용을 묶어 두는 상한. 평소 14일, 서버가 오래 꺼졌던 뒤 늦은 판정도 이 안에 든다
	public static final int MAX_DAYS = 62;

	private GrassLookupLimit() {
	}

	// 오늘까지 한 번에 불러올 수 있는 가장 이른 날
	public static LocalDate earliestDay(LocalDate today) {
		return today.minusDays(MAX_DAYS - 1);
	}

	// 그 주의 월요일이 조회 한도 밖이라 판정할 수 없는가
	public static boolean isExpired(LocalDate weekStart, LocalDate today) {
		return weekStart.isBefore(earliestDay(today));
	}

	// 조회 한도 안에서 판정할 수 있는 가장 이른 주(월요일)
	public static LocalDate earliestWeekStart(LocalDate today) {
		LocalDate monday = JudgmentWeek.mondayOf(earliestDay(today));
		return monday.isBefore(earliestDay(today)) ? monday.plusWeeks(1) : monday;
	}

}
