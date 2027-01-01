package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ExecutorService;

import org.junit.jupiter.api.Test;

import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.common.github.GitHubCallCounter.Key;
import com.jandilog.common.github.GitHubCallCounter.Kind;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.testsupport.auth.MutableClock;

// 시간당 GitHub 예산에서 여러 번을 한꺼번에 잡기(프로필 GitHub 정보 조회): 모자라면 하나도 잡지 않는다
class GrassCallBudgetReserveTest {

	private final MutableClock clock = new MutableClock();
	private final GitHubCallCounter counter = new GitHubCallCounter(clock);

	private GrassAutoRefreshService budget(int hourlyLimit) {
		clock.fixAt(LocalDateTime.of(2026, 12, 14, 10, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant());
		return new GrassAutoRefreshService(mock(MemberRepository.class), mock(GrassCacheService.class),
				mock(GrassHistoryCacheService.class), mock(GrassFetchFailures.class),
				new GrassMondayFreeze(clock, "0 0 7 * * MON"), counter, clock, hourlyLimit,
				mock(ExecutorService.class));
	}

	@Test
	void 남은_예산이_모자라면_하나도_잡지_않는다() {
		GrassAutoRefreshService budget = budget(3);

		assertThat(budget.reserveCalls(2)).isTrue();
		assertThat(budget.reserveCalls(2)).isFalse();
		// 남은 1은 그대로라 한 번은 잡힌다
		assertThat(budget.reserveCall()).isTrue();
		assertThat(budget.reserveCall()).isFalse();
	}

	@Test
	void 돌려주면_다시_잡을_수_있고_다음_시간에는_새로_센다() {
		GrassAutoRefreshService budget = budget(2);

		assertThat(budget.reserveCalls(2)).isTrue();
		budget.releaseCalls(2);
		assertThat(budget.reserveCalls(2)).isTrue();
		assertThat(budget.reserveCalls(1)).isFalse();

		clock.fixAt(clock.instant().plus(Duration.ofHours(1)));
		assertThat(budget.reserveCalls(2)).isTrue();
	}

	@Test
	void 잡고_더하고_돌려준_몫을_그_시간의_기록으로_센다() {
		GrassAutoRefreshService budget = budget(10);
		Instant ten = clock.instant();

		budget.reserveCalls(3);
		budget.reserveCall();
		budget.chargeCalls(4);
		budget.releaseCalls(2);
		// 모자라서 잡지 못한 것은 세지 않는다
		assertThat(budget.reserveCalls(9)).isFalse();
		assertThat(counter.drain()).containsExactly(Map.entry(new Key(ten, Kind.BUDGET), 6L));

		// 다음 정시에 돌려줘도 잡았던 시간에서 뺀다. 잡은 것보다 많이 빼지 않는다
		clock.fixAt(ten.plus(Duration.ofHours(1)));
		budget.releaseCall();
		assertThat(counter.drain()).containsExactly(Map.entry(new Key(ten, Kind.BUDGET), -1L));
		budget.reserveCall();
		budget.releaseCalls(5);
		assertThat(counter.drain().values()).containsExactly(0L);
	}

	@Test
	void 상한이_0이면_잡지_않는다() {
		assertThat(budget(0).reserveCalls(2)).isFalse();
	}

}
