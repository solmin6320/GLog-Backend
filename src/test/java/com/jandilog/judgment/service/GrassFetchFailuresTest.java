package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.testsupport.auth.MutableClock;

// 메모리 실패 기록: 10분 쿨다운, 같은 아이디에만 적용, 성공하면 지움, 크기 상한
class GrassFetchFailuresTest {

	private static final Instant NOW = Instant.parse("2026-10-14T03:00:00Z");

	private final MutableClock clock = new MutableClock();
	private GrassFetchFailures failures;

	@BeforeEach
	void setUp() {
		clock.fixAt(NOW);
		failures = new GrassFetchFailures(clock);
	}

	@Test
	void 실패는_10분_동안_쿨다운이고_사유는_성공할_때까지_남는다() {
		failures.recordFailure(1, "octocat", HoldReason.IDENTITY_MISMATCH);

		clock.fixAt(NOW.plus(GrassFetchFailures.COOLDOWN).minusSeconds(1));
		assertThat(failures.inCooldown(1, "octocat")).isTrue();
		clock.fixAt(NOW.plus(GrassFetchFailures.COOLDOWN));
		assertThat(failures.inCooldown(1, "octocat")).isFalse();
		assertThat(failures.lastFailure(1, "octocat")).contains(HoldReason.IDENTITY_MISMATCH);

		failures.clear(1);
		assertThat(failures.lastFailure(1, "octocat")).isEmpty();
	}

	@Test
	void 다른_아이디나_다른_회원에는_적용하지_않는다() {
		failures.recordFailure(1, "octocat", HoldReason.API_ERROR);

		assertThat(failures.inCooldown(1, "renamed")).isFalse();
		assertThat(failures.lastFailure(1, "renamed")).isEmpty();
		assertThat(failures.inCooldown(2, "octocat")).isFalse();
	}

	@Test
	void 상한에_닿으면_쿨다운이_끝난_항목부터_지운다() {
		for (long id = 0; id < GrassFetchFailures.MAX_ENTRIES; id++) {
			failures.recordFailure(id, "m" + id, HoldReason.API_ERROR);
		}
		clock.fixAt(NOW.plus(GrassFetchFailures.COOLDOWN).plusSeconds(1));

		failures.recordFailure(-1, "new", HoldReason.API_ERROR);

		assertThat(failures.size()).isEqualTo(1);
		assertThat(failures.inCooldown(-1, "new")).isTrue();
	}

}
