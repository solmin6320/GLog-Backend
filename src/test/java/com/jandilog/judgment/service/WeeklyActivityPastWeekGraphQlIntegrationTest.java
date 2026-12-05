package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// 프론트 QA B3 재현 시도(GraphQL 응답): 판정 전 지난 주의 verifiedDays가 같은 응답의 날짜별 값과 같다
class WeeklyActivityPastWeekGraphQlIntegrationTest extends AdminIntegrationTest {

	private static final String ACTIVITY = """
			query($week: String) {
			  myWeeklyActivity(weekStart: $week) {
			    verifiedDays recordCount grassAvailable judgment { status }
			    days { date hasGrass grassCount hasRecord recordCount }
			  }
			}
			""";

	@Autowired
	private GrassCacheService grassCacheService;
	@Autowired
	private Clock appClock;

	private long memberId;

	@AfterEach
	void removeGrassKey() {
		redis.delete(List.of(GrassCacheService.key(memberId, today())));
	}

	private LocalDate today() {
		return LocalDate.now(appClock.withZone(ZoneId.of("Asia/Seoul")));
	}

	@Test
	@DisplayName("판정 전 지난 주는 인증일과 날짜별 잔디 · 기록글이 같은 값을 센다")
	void pastWeekCountsMatchDays() {
		memberId = activeMember();
		LocalDate lastWeek = JudgmentWeek.mondayOf(today()).minusWeeks(1);
		// 가짜 클라이언트는 매일 기여 1을 준다
		grassCacheService.refresh(memberId, members.find(memberId).orElseThrow().githubLogin());
		data.postIndexRecord(memberId, lastWeek.plusDays(1));

		JsonNode week = dataOf(asMember(memberId, ACTIVITY, Map.of("week", lastWeek.toString())))
				.path("myWeeklyActivity");

		assertThat(week.path("judgment").isNull()).isTrue();
		assertThat(week.path("grassAvailable").asBoolean()).isTrue();
		long counted = 0;
		for (JsonNode day : week.path("days")) {
			assertThat(day.path("hasGrass").isBoolean()).isTrue();
			if (day.path("hasGrass").asBoolean() || day.path("hasRecord").asBoolean()) {
				counted++;
			}
		}
		assertThat(counted).isEqualTo(7);
		assertThat(week.path("verifiedDays").asInt()).isEqualTo(7);
		assertThat(week.path("recordCount").asInt()).isEqualTo(1);
	}

}
