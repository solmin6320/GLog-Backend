package com.jandilog.profile;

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.testsupport.admin.AdminIntegrationTest;

// 내 잔디 자동 최신화 (2026-12-22 사용자 결정)를 GraphQL로: 갱신 중 → 재조회하면 새 값, 실패하면 옛 시각, 남의 것은 1시간
@TestPropertySource(properties = "jandilog.grass.auto-refresh-hourly-limit=1500")
class OwnGrassAutoRefreshIntegrationTest extends AdminIntegrationTest {

	// 2045-03-08 수요일 12:00 KST
	private static final LocalDate TODAY = LocalDate.of(2045, 3, 8);
	private static final LocalDateTime NOW = TODAY.atTime(12, 0);
	private static final String SCREEN = """
			query($id: ID!) {
			  profile(memberId: $id) { grass { fetchedAt } grassStatus grassRefreshing }
			  memberActivityLog(memberId: $id, period: THIS_YEAR) { grassFetchedAt grassRefreshing }
			  myWeeklyActivity { grassFetchedAt grassRefreshing }
			}
			""";

	@Autowired
	private GrassAutoRefreshService autoRefreshService;

	private final List<Long> touched = new ArrayList<>();

	@BeforeEach
	void fixClock() {
		clock.fixAt(NOW.atZone(ZoneId.of("Asia/Seoul")).toInstant());
	}

	@AfterEach
	void removeGrassKeys() {
		touched.forEach(id -> redis.delete(List.of(GrassCacheService.key(id, TODAY),
				GrassCacheService.key(id, TODAY.minusDays(1)), GrassHistoryCacheService.key(id))));
	}

	private long member(LocalDateTime grassFetchedAt) {
		long id = activeMember();
		touched.add(id);
		seed(GrassCacheService.key(id, TODAY), id, GrassCacheService.defaultFrom(TODAY), grassFetchedAt);
		seed(GrassHistoryCacheService.key(id), id, LocalDate.of(2045, 1, 1), grassFetchedAt);
		return id;
	}

	private void seed(String key, long memberId, LocalDate from, LocalDateTime fetchedAt) {
		List<Map<String, Object>> days = from.datesUntil(TODAY.plusDays(1))
				.map(day -> Map.<String, Object>of("date", day.toString(), "count", 0)).toList();
		try {
			redis.opsForValue().set(key, objectMapper.writeValueAsString(Map.of("memberId", memberId, "from",
					from.toString(), "to", TODAY.toString(), "fetchedAt", fetchedAt.toString(), "days", days)),
					Duration.ofHours(1));
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException("잔디 캐시 JSON 변환 실패", e);
		}
	}

	private JsonNode screen(long viewer, long target) {
		return dataOf(asMember(viewer, SCREEN, Map.of("id", Long.toString(target))));
	}

	private void awaitRefresh(long memberId) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (autoRefreshService.isPending(memberId) && System.nanoTime() < deadline) {
			Thread.sleep(10);
		}
		assertThat(autoRefreshService.isPending(memberId)).isFalse();
	}

	@Test
	@DisplayName("10분 지난 내 잔디는 갱신 중으로 답하고, 끝난 뒤 재조회하면 새 시각이며 새 갱신을 시작하지 않는다")
	void refreshesOwnGrassOnce() throws InterruptedException {
		long me = member(NOW.minusMinutes(11));

		JsonNode first = screen(me, me);
		assertThat(first.path("profile").path("grassRefreshing").asBoolean()).isTrue();
		awaitRefresh(me);

		JsonNode again = screen(me, me);
		String now = "2045-03-08T12:00:00";
		assertThat(again.path("profile").path("grass").path("fetchedAt").asText()).isEqualTo(now);
		assertThat(again.path("profile").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(again.path("memberActivityLog").path("grassFetchedAt").asText()).isEqualTo(now);
		assertThat(again.path("memberActivityLog").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(again.path("myWeeklyActivity").path("grassFetchedAt").asText()).startsWith("2045-03-08T12:00");
		assertThat(again.path("myWeeklyActivity").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	@Test
	@DisplayName("갱신이 실패하면 갱신 시각은 옛 시각 그대로이고 갱신 중이 아니다")
	void failureKeepsOldTime() throws InterruptedException {
		long me = member(NOW.minusMinutes(11));
		grassClient.failFor(members.find(me).orElseThrow().githubLogin(), HoldReason.API_ERROR);

		assertThat(screen(me, me).path("profile").path("grassRefreshing").asBoolean()).isTrue();
		awaitRefresh(me);

		JsonNode again = screen(me, me);
		assertThat(again.path("profile").path("grass").path("fetchedAt").asText()).isEqualTo("2045-03-08T11:49:00");
		assertThat(again.path("profile").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(again.path("memberActivityLog").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	@Test
	@DisplayName("남의 화면은 10분이 지나도 갱신을 맡기지 않고 늘 false다")
	void othersStayHourly() {
		long viewer = member(NOW);
		long target = member(NOW.minusMinutes(30));

		JsonNode seen = screen(viewer, target);

		assertThat(seen.path("profile").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(seen.path("memberActivityLog").path("grassRefreshing").asBoolean(true)).isFalse();
		assertThat(autoRefreshService.isPending(target)).isFalse();
		assertThat(grassClient.calls()).isZero();
	}

}
