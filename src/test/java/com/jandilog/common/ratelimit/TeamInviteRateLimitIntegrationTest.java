package com.jandilog.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.team.support.TeamGql;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 아이디 초대 회원별 1분 10번 · 하루 50번 (2026-12-14 사용자 결정). 넘으면 RATE_LIMITED이고 초대가 만들어지지 않는다
@TestPropertySource(properties = {
		"jandilog.write-limit.team-invite=10",
		"jandilog.write-limit.daily.team-invite=50" })
class TeamInviteRateLimitIntegrationTest extends TeamIntegrationTest {

	private final List<Long> limited = new ArrayList<>();

	@AfterEach
	void cleanLimitKeys() {
		Set<String> keys = redis.keys(WriteRateLimiter.KEY_PREFIX + "*" + WriteKind.TEAM_INVITE.keyName() + ":*");
		if (keys == null) {
			return;
		}
		for (String key : keys) {
			for (long memberId : limited) {
				if (key.endsWith(":" + memberId)) {
					redis.delete(key);
				}
			}
		}
		limited.clear();
	}

	private GraphQlResponse invite(long actor, CreatedTeam team, long invitee) {
		return gql(actor, TeamGql.INVITE, Map.of("id", Long.toString(team.id()), "login", loginOf(invitee)));
	}

	private static void assertRateLimited(GraphQlResponse response, long maxRetryAfter) {
		assertThat(response.errorCode()).as(response.rawBody()).isEqualTo(ErrorCode.RATE_LIMITED.name());
		JsonNode retryAfter = response.body().path("errors").path(0).path("extensions").path("retryAfterSeconds");
		assertThat(retryAfter.isNumber()).as(response.rawBody()).isTrue();
		assertThat(retryAfter.asLong()).isBetween(1L, maxRetryAfter);
	}

	@Test
	void 일분에_10번까지_보내고_11번째는_막는다() {
		long leader = member();
		limited.add(leader);
		CreatedTeam team = newTeam(leader);
		for (int i = 0; i < 10; i++) {
			assertGraphQlOk(invite(leader, team, member()));
		}
		long eleventh = member();

		assertRateLimited(invite(leader, team, eleventh), 60L);
		assertThat(invitationRows(team.id(), eleventh)).isEmpty();

		// 회원마다 따로 센다
		long mate = joinedMember(team);
		limited.add(mate);
		assertGraphQlOk(invite(mate, team, eleventh));
	}

	@Test
	void 하루에_50번까지_보내고_51번째는_자정까지_막는다() {
		long leader = member();
		limited.add(leader);
		CreatedTeam team = newTeam(leader);
		for (int i = 0; i < 50; i++) {
			if (i % 10 == 0) {
				redis.delete(WriteRateLimiter.key(leader, WriteKind.TEAM_INVITE));
			}
			assertGraphQlOk(invite(leader, team, member()));
		}
		redis.delete(WriteRateLimiter.key(leader, WriteKind.TEAM_INVITE));
		long late = member();

		assertRateLimited(invite(leader, team, late), 86_400L);
		assertThat(invitationRows(team.id(), late)).isEmpty();
	}

}
