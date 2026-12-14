package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.ExecutorService;

import org.junit.jupiter.api.Test;

import com.jandilog.member.repository.MemberRepository;
import com.jandilog.testsupport.auth.MutableClock;

// 시간당 GitHub 예산에서 여러 번을 한꺼번에 잡기(프로필 GitHub 정보 조회): 모자라면 하나도 잡지 않는다
class GrassCallBudgetReserveTest {

	private final MutableClock clock = new MutableClock();

	private GrassAutoRefreshService budget(int hourlyLimit) {
		clock.fixAt(LocalDateTime.of(2026, 12, 14, 10, 0).atZone(ZoneId.of("Asia/Seoul")).toInstant());
		return new GrassAutoRefreshService(mock(MemberRepository.class), mock(GrassCacheService.class),
				mock(GrassHistoryCacheService.class), mock(GrassFetchFailures.class),
				new GrassMondayFreeze(clock, "0 0 7 * * MON"), clock, hourlyLimit, mock(ExecutorService.class));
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
	void 상한이_0이면_잡지_않는다() {
		assertThat(budget(0).reserveCalls(2)).isFalse();
	}

}
