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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// 내 주간 활동(GraphQL): 2주 캐시가 덮지 못하는 판정 전 지난 주를 전체 이력 캐시로 채우고, 판정 값이 저장된 주는 그대로다
class WeeklyActivityHistoryFillIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2045-03-08 수요일 12:00 KST. 2주 캐시는 지난 주 월요일(02-27)부터
	private static final LocalDate TODAY = LocalDate.of(2045, 3, 8);
	private static final LocalDate TWO_WEEKS_AGO = LocalDate.of(2045, 2, 20);
	private static final String ACTIVITY = """
			query($week: String) {
			  myWeeklyActivity(weekStart: $week) {
			    verifiedDays recordCount grassAvailable grassFetchedAt judgment { status }
			    days { date hasGrass grassCount hasRecord }
			  }
			}
			""";

	private long memberId;

	@BeforeEach
	void fixClock() {
		clock.fixAt(TODAY.atTime(12, 0).atZone(KST).toInstant());
	}

	@AfterEach
	void removeGrassKeys() {
		redis.delete(List.of(GrassCacheService.key(memberId, TODAY), GrassHistoryCacheService.key(memberId)));
	}

	private void seed(String key, LocalDate from, Map<LocalDate, Integer> counts, LocalDateTime fetchedAt) {
		List<Map<String, Object>> days = new ArrayList<>();
		for (LocalDate date = from; !date.isAfter(TODAY); date = date.plusDays(1)) {
			days.add(Map.of("date", date.toString(), "count", counts.getOrDefault(date, 0)));
		}
		Map<String, Object> entry = Map.of("memberId", memberId, "from", from.toString(), "to", TODAY.toString(),
				"fetchedAt", fetchedAt.toString(), "days", days);
		try {
			redis.opsForValue().set(key, objectMapper.writeValueAsString(entry), Duration.ofHours(1));
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException("잔디 캐시 JSON 변환 실패", e);
		}
	}

	private JsonNode weekOf(LocalDate weekStart) {
		return dataOf(asMember(memberId, ACTIVITY, Map.of("week", weekStart.toString()))).path("myWeeklyActivity");
	}

	@Test
	@DisplayName("2주 캐시가 덮지 않는 판정 전 주는 전체 이력 캐시로 잔디와 인증일을 채운다")
	void fillsFromHistory() {
		memberId = activeMember();
		seed(GrassCacheService.key(memberId, TODAY), GrassCacheService.defaultFrom(TODAY), Map.of(),
				TODAY.atTime(11, 0));
		seed(GrassHistoryCacheService.key(memberId), LocalDate.of(2045, 1, 1),
				Map.of(TWO_WEEKS_AGO, 2, TWO_WEEKS_AGO.plusDays(3), 1), TODAY.atTime(6, 0));
		data.postIndexRecord(memberId, TWO_WEEKS_AGO.plusDays(5));

		JsonNode week = weekOf(TWO_WEEKS_AGO);

		assertThat(week.path("judgment").isNull()).isTrue();
		assertThat(week.path("grassAvailable").asBoolean()).isTrue();
		assertThat(week.path("grassFetchedAt").asText()).isEqualTo("2045-03-08T11:00:00");
		JsonNode days = week.path("days");
		assertThat(days.get(0).path("grassCount").asInt()).isEqualTo(2);
		assertThat(days.get(1).path("hasGrass").asBoolean()).isFalse();
		assertThat(days.get(3).path("hasGrass").asBoolean()).isTrue();
		assertThat(week.path("verifiedDays").asInt()).isEqualTo(3);
		assertThat(week.path("recordCount").asInt()).isEqualTo(1);
	}

	@Test
	@DisplayName("판정 값이 저장된 주는 전체 이력 캐시가 있어도 판정 시점 값을 보여준다")
	void storedWeekUnchanged() {
		memberId = activeMember();
		long judgmentId = data.pass(memberId, TWO_WEEKS_AGO);
		for (int i = 0; i < 7; i++) {
			jdbc.update("insert into judgment_day (judgment_id, day, has_grass, has_record) values (?, ?, ?, ?)",
					judgmentId, TWO_WEEKS_AGO.plusDays(i), i < 4, i == 0);
		}
		seed(GrassHistoryCacheService.key(memberId), LocalDate.of(2045, 1, 1), Map.of(), TODAY.atTime(6, 0));

		JsonNode week = weekOf(TWO_WEEKS_AGO);

		assertThat(week.path("judgment").path("status").asText()).isEqualTo("PASS");
		assertThat(week.path("grassFetchedAt").isNull()).isTrue();
		assertThat(week.path("verifiedDays").asInt()).isEqualTo(4);
		JsonNode days = week.path("days");
		for (int i = 0; i < 7; i++) {
			assertThat(days.get(i).path("hasGrass").asBoolean()).isEqualTo(i < 4);
			assertThat(days.get(i).path("grassCount").isNull()).isTrue();
		}
	}

}
