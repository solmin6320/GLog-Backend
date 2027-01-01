package com.jandilog.testsupport.judgment;

import java.time.LocalDate;
import java.util.List;

import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.service.GrassHistoryClient;

// 전체 이력만 답을 정하는 가짜 클라이언트. 최근 1년은 전체 이력에서 잘라 준다
@FunctionalInterface
public interface FakeGrassHistoryClient extends GrassHistoryClient {

	@Override
	default List<GrassDay> fetchYearDailyContributions(Long githubId, String githubLogin, LocalDate from,
			LocalDate to) {
		return fetchAllDailyContributions(githubId, githubLogin, to).stream()
				.filter(day -> !day.date().isBefore(from))
				.toList();
	}

}
