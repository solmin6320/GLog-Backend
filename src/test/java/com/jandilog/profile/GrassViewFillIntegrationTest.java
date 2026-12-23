package com.jandilog.profile;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.testsupport.admin.AdminIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 캐시가 빈 회원의 본인 화면(프로필 잔디, 이번 주 주간 활동)은 GitHub를 한 번만 불러 채운다.
// 남의 프로필·지난 주는 부르지 않고, 실패하면 쿨다운 동안 다시 부르지 않는다 (2026-12-05 PM 결정 D-a~D-e)
class GrassViewFillIntegrationTest extends AdminIntegrationTest {

	private static final String PROFILE = """
			query($id: ID!) {
			  profile(memberId: $id) { grass { from to fetchedAt days { date count } } }
			}
			""";
	private static final String ACTIVITY = """
			query($week: String) {
			  myWeeklyActivity(weekStart: $week) { verifiedDays grassAvailable grassFetchedAt banner days { date hasGrass } }
			}
			""";

	@Autowired
	private Clock appClock;

	private final List<Long> touched = new ArrayList<>();

	@AfterEach
	void removeGrassKeys() {
		LocalDate today = today();
		touched.forEach(id -> redis.delete(List.of(GrassCacheService.key(id, today),
				GrassCacheService.key(id, today.minusDays(1)))));
	}

	private LocalDate today() {
		return LocalDate.now(appClock.withZone(ZoneId.of("Asia/Seoul")));
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private GraphQlResponse profile(long viewer, long target) {
		return asMember(viewer, PROFILE, Map.of("id", Long.toString(target)));
	}

	private JsonNode activity(long memberId, String weekStart) {
		Map<String, Object> variables = new java.util.HashMap<>();
		variables.put("week", weekStart);
		return dataOf(asMember(memberId, ACTIVITY, variables)).path("myWeeklyActivity");
	}

	@Test
	@DisplayName("본인 프로필은 캐시가 없으면 2주 잔디를 한 번 불러 보여 주고 다시 볼 때는 부르지 않는다")
	void ownProfileFillsOnce() {
		long me = member();

		JsonNode grass = dataOf(profile(me, me)).path("profile").path("grass");
		JsonNode again = dataOf(profile(me, me)).path("profile").path("grass");

		assertThat(grassClient.calls()).isEqualTo(1);
		assertThat(grass.path("from").asString()).isEqualTo(GrassCacheService.defaultFrom(today()).toString());
		assertThat(grass.path("to").asString()).isEqualTo(today().toString());
		assertThat(grass.path("fetchedAt").asString()).isNotBlank();
		assertThat(again).isEqualTo(grass);
	}

	@Test
	@DisplayName("남의 프로필은 캐시가 없어도 GitHub를 부르지 않는다")
	void othersProfileReadsCacheOnly() {
		long viewer = member();
		long target = member();

		GraphQlResponse response = profile(viewer, target);

		assertThat(response.hasErrors()).isFalse();
		assertThat(response.data().path("profile").path("grass").isNull()).isTrue();
		assertThat(grassClient.calls()).isZero();
	}

	@Test
	@DisplayName("채움이 실패하면 오류 없이 null이고 쿨다운 동안 다시 불러도 GitHub를 부르지 않는다")
	void failureCoolsDown() {
		long me = member();
		grassClient.failFor(members.find(me).orElseThrow().githubLogin(), HoldReason.API_ERROR);

		GraphQlResponse first = profile(me, me);
		GraphQlResponse second = profile(me, me);
		JsonNode week = activity(me, null);

		assertThat(first.hasErrors()).isFalse();
		assertThat(first.data().path("profile").path("grass").isNull()).isTrue();
		assertThat(second.data().path("profile").path("grass").isNull()).isTrue();
		assertThat(week.path("grassAvailable").asBoolean()).isFalse();
		assertThat(week.path("banner").asString()).isEqualTo("GRASS_NOT_LOADED");
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	@Test
	@DisplayName("내 주간 활동은 이번 주를 볼 때 캐시가 없으면 한 번 채우고 인증일을 계산한다")
	void weeklyActivityFillsThisWeek() {
		long me = member();

		JsonNode first = activity(me, null);
		JsonNode thisWeek = activity(me, JudgmentWeek.mondayOf(today()).toString());

		assertThat(grassClient.calls()).isEqualTo(1);
		assertThat(first.path("grassAvailable").asBoolean()).isTrue();
		assertThat(first.path("grassFetchedAt").asString()).isNotBlank();
		// 가짜 클라이언트는 매일 기여 1을 준다. 이번 주 지난 날은 모두 인증일이다
		long elapsedDays = JudgmentWeek.mondayOf(today()).datesUntil(today().plusDays(1)).count();
		assertThat(first.path("verifiedDays").asInt()).isEqualTo((int) elapsedDays);
		assertThat(thisWeek.path("grassAvailable").asBoolean()).isTrue();
	}

	@Test
	@DisplayName("지난 주를 볼 때는 캐시가 없어도 GitHub를 부르지 않는다")
	void pastWeekDoesNotFill() {
		long me = member();

		JsonNode lastWeek = activity(me, JudgmentWeek.mondayOf(today()).minusWeeks(1).toString());

		assertThat(lastWeek.path("grassAvailable").asBoolean()).isFalse();
		assertThat(grassClient.calls()).isZero();
	}

}
