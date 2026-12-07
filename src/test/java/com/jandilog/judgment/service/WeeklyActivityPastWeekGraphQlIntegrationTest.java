package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// 프론트 QA B3 회귀(GraphQL 응답): 판정 전 지난 주의 verifiedDays가 같은 응답의 날짜별 값과 같다
class WeeklyActivityPastWeekGraphQlIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final String ACTIVITY = """
			query($week: String) {
			  myWeeklyActivity(weekStart: $week) {
			    verifiedDays recordCount grassAvailable judgment { status }
			    days { date hasGrass grassCount hasRecord recordCount }
			  }
			}
			""";

	private long memberId;

	@AfterEach
	void removeGrassKey() {
		redis.delete(List.of(GrassCacheService.key(memberId, today())));
	}

	private LocalDate today() {
		return LocalDate.now(clock.withZone(KST));
	}

	// 오늘 키의 잔디 캐시. 지난 주 월요일부터 오늘까지 채우고 지정하지 않은 날은 0칸이다
	private void seedGrassCache(Map<LocalDate, Integer> counts) {
		LocalDate from = GrassCacheService.defaultFrom(today());
		List<Map<String, Object>> days = new ArrayList<>();
		for (LocalDate day = from; !day.isAfter(today()); day = day.plusDays(1)) {
			days.add(Map.of("date", day.toString(), "count", counts.getOrDefault(day, 0)));
		}
		Map<String, Object> entry = Map.of("memberId", memberId, "from", from.toString(), "to", today().toString(),
				"fetchedAt", LocalDateTime.now(clock.withZone(KST)).toString(), "days", days);
		try {
			redis.opsForValue().set(GrassCacheService.key(memberId, today()), objectMapper.writeValueAsString(entry),
					Duration.ofHours(1));
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException("잔디 캐시 JSON 변환 실패", e);
		}
	}

	private JsonNode weekOf(LocalDate weekStart) {
		return dataOf(asMember(memberId, ACTIVITY, Map.of("week", weekStart.toString()))).path("myWeeklyActivity");
	}

	@Test
	@DisplayName("판정 전 지난 주에 잔디·기록글·빈 날이 섞여도 인증일은 날짜별 값과 같고 겹친 날은 한 번만 센다")
	void pastWeekCountsMatchDays() {
		memberId = activeMember();
		LocalDate lastWeek = JudgmentWeek.mondayOf(today()).minusWeeks(1);
		// 월 잔디, 화 기록글, 수 잔디+기록글, 금 잔디, 목·토·일 빈 날
		seedGrassCache(Map.of(lastWeek, 3, lastWeek.plusDays(2), 1, lastWeek.plusDays(4), 2));
		data.postIndexRecord(memberId, lastWeek.plusDays(1));
		data.postIndexRecord(memberId, lastWeek.plusDays(2));

		JsonNode week = weekOf(lastWeek);

		assertThat(week.path("judgment").isNull()).isTrue();
		assertThat(week.path("grassAvailable").asBoolean()).isTrue();
		List<Boolean> grass = new ArrayList<>();
		List<Boolean> records = new ArrayList<>();
		long counted = 0;
		for (JsonNode day : week.path("days")) {
			assertThat(day.path("hasGrass").isBoolean()).isTrue();
			grass.add(day.path("hasGrass").asBoolean());
			records.add(day.path("hasRecord").asBoolean());
			if (day.path("hasGrass").asBoolean() || day.path("hasRecord").asBoolean()) {
				counted++;
			}
		}
		assertThat(grass).containsExactly(true, false, true, false, true, false, false);
		assertThat(records).containsExactly(false, true, true, false, false, false, false);
		assertThat(counted).isEqualTo(4);
		assertThat(week.path("verifiedDays").asInt()).isEqualTo(4);
		assertThat(week.path("recordCount").asInt()).isEqualTo(2);
	}

	@Test
	@DisplayName("캐시가 덮지 않는 2주 전 미판정 주는 인증일과 날짜별 잔디를 모두 null로 낸다")
	void twoWeeksAgoIsUnknown() {
		memberId = activeMember();
		LocalDate twoWeeksAgo = JudgmentWeek.mondayOf(today()).minusWeeks(2);
		seedGrassCache(Map.of(twoWeeksAgo.plusWeeks(1), 1));
		data.postIndexRecord(memberId, twoWeeksAgo.plusDays(3));

		JsonNode week = weekOf(twoWeeksAgo);

		assertThat(week.path("judgment").isNull()).isTrue();
		assertThat(week.path("grassAvailable").asBoolean()).isFalse();
		assertThat(week.path("verifiedDays").isNull()).isTrue();
		for (JsonNode day : week.path("days")) {
			assertThat(day.path("hasGrass").isNull()).isTrue();
		}
		assertThat(week.path("days").get(3).path("hasRecord").asBoolean()).isTrue();
		assertThat(week.path("recordCount").asInt()).isEqualTo(1);
	}

}
