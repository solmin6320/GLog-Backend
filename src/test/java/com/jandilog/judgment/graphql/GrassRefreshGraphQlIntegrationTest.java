package com.jandilog.judgment.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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

import tools.jackson.databind.JsonNode;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassManualRefreshService;
import com.jandilog.judgment.service.GrassRequestRefreshService;
import com.jandilog.testsupport.admin.AdminIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.judgment.GrassRefreshAwait;

// 잔디 [새로고침] refreshMyGrass (2026-12-12 사용자 결정): 로그인한 ACTIVE 회원만, 응답 형식, 10분 간격과 오류 extensions.
// 새로고침도 자동 갱신과 같은 시간당 예산을 써서(보안 검토 L3) 이 테스트만 상한을 연다(공통 테스트 설정은 0)
@TestPropertySource(properties = "jandilog.grass.auto-refresh-hourly-limit=1000")
class GrassRefreshGraphQlIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일 12:00 KST
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 14, 12, 0);
	private static final String REFRESH = "mutation { refreshMyGrass { fetchedAt nextAvailableAt } }";

	@Autowired
	private GrassRequestRefreshService requestRefreshService;
	@Autowired
	private GrassAutoRefreshService autoRefreshService;

	private final List<Long> touched = new ArrayList<>();

	@BeforeEach
	void fixClock() {
		clock.fixAt(NOW.atZone(KST).toInstant());
	}

	@AfterEach
	void removeKeys() {
		touched.forEach(this::awaitIdle);
		LocalDate today = NOW.toLocalDate();
		touched.forEach(id -> redis.delete(List.of(GrassCacheService.key(id, today),
				GrassCacheService.key(id, today.minusDays(1)), GrassHistoryCacheService.key(id),
				GrassManualRefreshService.key(id))));
		clock.reset();
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	// 응답 뒤에 도는 잔디 확인까지 끝난 다음 돌아온다
	private GraphQlResponse refresh(long memberId) {
		GraphQlResponse response = asMember(memberId, REFRESH, Map.of());
		awaitIdle(memberId);
		return response;
	}

	private void awaitIdle(long memberId) {
		GrassRefreshAwait.awaitIdle(requestRefreshService, autoRefreshService, memberId);
	}

	@Test
	@DisplayName("비로그인은 UNAUTHENTICATED이고 GitHub를 부르지 않는다")
	void anonymousRejected() {
		GraphQlResponse response = graphQl.post(null, REFRESH);

		assertThat(response.errorCode()).isEqualTo("UNAUTHENTICATED");
		assertThat(grassClient.calls()).isZero();
	}

	@Test
	@DisplayName("성공하면 갱신 시각과 10분 뒤 시각을 KST ISO-8601로 주고 2주 캐시가 생긴다")
	void successShape() {
		long me = member();

		JsonNode result = dataOf(refresh(me)).path("refreshMyGrass");

		assertThat(result.path("fetchedAt").asString()).isEqualTo("2026-10-14T12:00:00");
		assertThat(result.path("nextAvailableAt").asString()).isEqualTo("2026-10-14T12:10:00");
		assertThat(grassClient.calls()).isEqualTo(1);
		assertThat(redis.hasKey(GrassCacheService.key(me, NOW.toLocalDate()))).isTrue();
		assertThat(redis.opsForValue().get(GrassManualRefreshService.key(me))).isEqualTo("2026-10-14T12:00:00");
	}

	@Test
	@DisplayName("10분 안에 다시 누르면 GRASS_REFRESH_TOO_SOON과 retryAfterSeconds를 주고 GitHub를 부르지 않는다")
	void tooSoon() {
		long me = member();
		dataOf(refresh(me));

		GraphQlResponse again = refresh(me);

		assertThat(again.errorCode()).isEqualTo("GRASS_REFRESH_TOO_SOON");
		JsonNode extensions = again.body().path("errors").path(0).path("extensions");
		assertThat(extensions.path("retryAfterSeconds").asLong()).isBetween(1L, 600L);
		assertThat(extensions.path("reason").asString()).isEqualTo("INTERVAL");
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	@Test
	@DisplayName("GitHub 실패는 사유별 코드로 거부하고 간격은 남는다")
	void githubFailures() {
		long apiFail = member();
		grassClient.failFor(members.find(apiFail).orElseThrow().githubLogin(), HoldReason.API_ERROR);
		long renamed = member();
		grassClient.failFor(members.find(renamed).orElseThrow().githubLogin(), HoldReason.IDENTITY_MISMATCH);

		assertThat(refresh(apiFail).errorCode()).isEqualTo("GRASS_FETCH_FAILED");
		assertThat(refresh(renamed).errorCode()).isEqualTo("GRASS_IDENTITY_MISMATCH");
		assertThat(refresh(apiFail).errorCode()).isEqualTo("GRASS_REFRESH_TOO_SOON");

		JsonNode status = dataOf(asMember(renamed, "query($id: ID!) { profile(memberId: $id) { grassStatus } }",
				Map.of("id", Long.toString(renamed)))).path("profile").path("grassStatus");
		assertThat(status.asString()).isEqualTo("IDENTITY_MISMATCH");
	}

	@Test
	@DisplayName("월요일 07:39는 GitHub를 부르지 않고 07:40까지 남은 초로 거부한다")
	void mondayFreeze() {
		long me = member();
		// 2026-10-12 월요일
		clock.fixAt(Instant.from(LocalDateTime.of(2026, 10, 12, 7, 39).atZone(KST)));

		GraphQlResponse response = refresh(me);

		assertThat(response.errorCode()).isEqualTo("GRASS_REFRESH_TOO_SOON");
		JsonNode extensions = response.body().path("errors").path(0).path("extensions");
		assertThat(extensions.path("retryAfterSeconds").asLong()).isEqualTo(60L);
		assertThat(extensions.path("reason").asString()).isEqualTo("JUDGMENT_PROTECTION");
		assertThat(grassClient.calls()).isZero();
		assertThat(redis.hasKey(GrassManualRefreshService.key(me))).isFalse();
	}

	@Test
	@DisplayName("10분이 지나면 다시 누를 수 있다")
	void afterInterval() {
		long me = member();
		dataOf(refresh(me));
		// Redis TTL은 실제 시간으로 줄어 키를 지워 간격이 끝난 것으로 만든다
		redis.delete(GrassManualRefreshService.key(me));
		clock.fixAt(Instant.from(NOW.plusMinutes(11).atZone(KST)));

		JsonNode result = dataOf(refresh(me)).path("refreshMyGrass");

		assertThat(result.path("nextAvailableAt").asString()).isEqualTo("2026-10-14T12:21:00");
		assertThat(grassClient.calls()).isEqualTo(2);
	}

}
