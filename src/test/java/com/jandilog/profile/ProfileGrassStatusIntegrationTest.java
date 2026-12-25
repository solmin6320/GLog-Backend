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
import tools.jackson.databind.ObjectMapper;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.common.security.OAuthLoginSuccessHandler;
import com.jandilog.testsupport.admin.AdminIntegrationTest;
import com.jandilog.testsupport.auth.OAuthLoginDriver;
import com.jandilog.testsupport.judgment.FakeGrassClient;

// 프로필 잔디 상태(정상·미수집·아이디 변경·비공개 기여 의심)와 경고 카드의 연속 통과 수
class ProfileGrassStatusIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final String PROFILE = """
			query($id: ID!) {
			  profile(memberId: $id) { grassStatus grass { from } warning { onHold warningCount streak } }
			}
			""";

	@Autowired
	private GrassCacheService grassCacheService;
	@Autowired
	private Clock appClock;
	@Autowired
	private ObjectMapper objectMapper;
	@Autowired
	private OAuthLoginSuccessHandler loginSuccessHandler;

	private final List<Long> touched = new ArrayList<>();

	@AfterEach
	void removeGrassKeys() {
		LocalDate today = today();
		touched.forEach(id -> redis.delete(List.of(GrassCacheService.key(id, today),
				GrassCacheService.key(id, today.minusDays(1)))));
	}

	private LocalDate today() {
		return LocalDate.now(appClock.withZone(KST));
	}

	private long member() {
		long id = activeMember();
		touched.add(id);
		return id;
	}

	private String login(long memberId) {
		return members.find(memberId).orElseThrow().githubLogin();
	}

	private long githubId(long memberId) {
		return members.find(memberId).orElseThrow().githubId();
	}

	private JsonNode profile(long viewer, long target) {
		return dataOf(asMember(viewer, PROFILE, Map.of("id", Long.toString(target)))).path("profile");
	}

	@Test
	@DisplayName("캐시가 있으면 OK, 없으면 NOT_LOADED이고 남이 봐도 같다")
	void okAndNotLoaded() {
		long viewer = member();
		long cached = member();
		long missing = member();
		grassCacheService.refresh(cached, githubId(cached), login(cached));

		assertThat(profile(viewer, cached).path("grassStatus").asString()).isEqualTo("OK");
		assertThat(profile(cached, cached).path("grassStatus").asString()).isEqualTo("OK");
		JsonNode notLoaded = profile(viewer, missing);
		assertThat(notLoaded.path("grassStatus").asString()).isEqualTo("NOT_LOADED");
		assertThat(notLoaded.path("grass").isNull()).isTrue();
	}

	@Test
	@DisplayName("잔디 조회가 아이디 변경으로 실패하면 본인 · 타인 모두 IDENTITY_MISMATCH이고 API 오류는 NOT_LOADED다")
	void identityMismatch() {
		long viewer = member();
		long renamed = member();
		long apiError = member();
		grassClient.failFor(login(renamed), HoldReason.IDENTITY_MISMATCH);
		grassClient.failFor(login(apiError), HoldReason.API_ERROR);

		// 본인 화면 채움이 실패를 남긴다
		assertThat(profile(renamed, renamed).path("grassStatus").asString()).isEqualTo("IDENTITY_MISMATCH");
		assertThat(profile(viewer, renamed).path("grassStatus").asString()).isEqualTo("IDENTITY_MISMATCH");
		assertThat(profile(apiError, apiError).path("grassStatus").asString()).isEqualTo("NOT_LOADED");
	}

	@Test
	@DisplayName("아이디 변경으로 실패한 뒤 다시 로그인해 아이디가 바뀌면 쿨다운 없이 바로 다시 불러 상태가 OK가 된다 (E-08)")
	void reloginClearsIdentityMismatch() {
		long me = member();
		var before = members.find(me).orElseThrow();
		grassClient.failFor(before.githubLogin(), HoldReason.IDENTITY_MISMATCH);

		JsonNode failed = profile(me, me);
		assertThat(failed.path("grassStatus").asString()).isEqualTo("IDENTITY_MISMATCH");
		assertThat(failed.path("grass").isNull()).isTrue();
		// 쿨다운 중이라 같은 아이디로는 다시 부르지 않는다
		assertThat(profile(me, me).path("grassStatus").asString()).isEqualTo("IDENTITY_MISMATCH");
		assertThat(grassClient.calls()).isEqualTo(1);

		String renamed = before.githubLogin() + "-new";
		OAuthLoginDriver.LoginResult login = new OAuthLoginDriver(loginSuccessHandler).login(before.githubId(), renamed,
				before.nickname());
		assertThat(login.error()).isNull();
		assertThat(members.find(me).orElseThrow().githubLogin()).isEqualTo(renamed);

		// 10분 쿨다운을 기다리지 않고 본인 화면이 바로 다시 불러 채운다
		JsonNode recovered = profile(me, me);
		assertThat(grassClient.calls()).isEqualTo(2);
		assertThat(recovered.path("grassStatus").asString()).isEqualTo("OK");
		assertThat(recovered.path("grass").path("from").asString()).isNotBlank();
	}

	@Test
	@DisplayName("기여 합이 0인데 이번 주 기록글이 있으면 CONTRIBUTIONS_HIDDEN, 기록글이 없으면 OK다")
	void contributionsHidden() {
		long viewer = member();
		long hidden = member();
		long quiet = member();
		GrassCacheService zeroWriter = new GrassCacheService(redis,
				(githubId, githubLogin, from, to) -> FakeGrassClient.uniform(from, to, 0), appClock, objectMapper);
		zeroWriter.refresh(hidden, githubId(hidden), login(hidden));
		zeroWriter.refresh(quiet, githubId(quiet), login(quiet));
		data.postIndexRecord(hidden, today());

		assertThat(profile(viewer, hidden).path("grassStatus").asString()).isEqualTo("CONTRIBUTIONS_HIDDEN");
		assertThat(profile(viewer, quiet).path("grassStatus").asString()).isEqualTo("OK");
	}

	@Test
	@DisplayName("경고 카드의 연속 통과 수는 경고 요약과 같은 계산이고 보류 중이면 null이다")
	void streak() {
		long viewer = member();
		long passed = member();
		long held = member();
		LocalDate thisWeek = JudgmentWeek.mondayOf(today());
		data.pass(passed, thisWeek.minusWeeks(1));
		data.hold(held, thisWeek.minusWeeks(1), "API_ERROR", 0);

		JsonNode passedWarning = profile(viewer, passed).path("warning");
		assertThat(passedWarning.path("streak").asInt()).isEqualTo(1);
		assertThat(profile(viewer, viewer).path("warning").path("streak").asInt()).isZero();
		JsonNode heldWarning = profile(viewer, held).path("warning");
		assertThat(heldWarning.path("onHold").asBoolean()).isTrue();
		assertThat(heldWarning.path("streak").isNull()).isTrue();
	}

}
