package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;

// 기동 잔디 보충: 오늘 캐시가 없는 활성 회원만 채우고, 회원별 실패는 세고 넘어가며, 종료 신호면 멈춘다
class GrassStartupRefillServiceTest {

	private JudgmentSourceRepository sources;
	private GrassCacheService grass;
	private GrassHistoryCacheService history;
	private GrassStartupRefillService service;

	@BeforeEach
	void setUp() {
		sources = mock(JudgmentSourceRepository.class);
		grass = mock(GrassCacheService.class);
		history = mock(GrassHistoryCacheService.class);
		service = new GrassStartupRefillService(sources, grass, history);
		when(grass.todayState(anyLong())).thenReturn(GrassCacheState.PRESENT);
		when(history.state(anyLong())).thenReturn(GrassCacheState.PRESENT);
	}

	@Test
	void 캐시가_없는_회원만_채우고_있는_회원과_Redis를_못_읽은_회원은_부르지_않는다() {
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "one", 101L),
				new MemberRef(2, "two", 102L), new MemberRef(3, "three", 103L)));
		when(grass.todayState(1)).thenReturn(GrassCacheState.ABSENT);
		when(history.state(1)).thenReturn(GrassCacheState.ABSENT);
		when(grass.todayState(3)).thenReturn(GrassCacheState.UNREADABLE);
		when(history.state(3)).thenReturn(GrassCacheState.UNREADABLE);

		GrassStartupRefillService.Summary summary = service.refillMissing(() -> false);

		assertThat(summary).isEqualTo(new GrassStartupRefillService.Summary(3, 1, 1, 0, 4, false, Map.of()));
		verify(grass).getOrFetch(1, 101L, "one");
		verify(history).refresh(1, 101L, "one");
		verify(grass, never()).getOrFetch(2, 102L, "two");
		verify(grass, never()).getOrFetch(3, 103L, "three");
		verify(history, never()).refresh(3, 103L, "three");
	}

	@Test
	void 회원별_실패는_사유_분포로_세고_나머지는_이어서_한다() {
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "one", 101L),
				new MemberRef(2, "two", 102L), new MemberRef(3, "three", 103L)));
		when(grass.todayState(anyLong())).thenReturn(GrassCacheState.ABSENT);
		when(grass.getOrFetch(1, 101L, "one"))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, 429, "GitHub 응답 상태 429", null));
		when(grass.getOrFetch(2, 102L, "two"))
				.thenThrow(new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "다른 계정"));
		when(grass.getOrFetch(3, 103L, "three")).thenThrow(new ResourceAccessException("시험용 통신 실패"));

		GrassStartupRefillService.Summary summary = service.refillMissing(() -> false);

		assertThat(summary.failed()).isEqualTo(3);
		assertThat(summary.grassFilled()).isZero();
		assertThat(summary.failureReasons()).isEqualTo(Map.of("API_ERROR/429", 1, "IDENTITY_MISMATCH", 1,
				"UNEXPECTED/ResourceAccessException", 1));
	}

	@Test
	void 종료_신호가_오면_다음_회원으로_넘어가지_않는다() {
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "one", 101L),
				new MemberRef(2, "two", 102L)));
		when(grass.todayState(anyLong())).thenReturn(GrassCacheState.ABSENT);
		AtomicInteger checks = new AtomicInteger();

		// 첫 회원의 2주 캐시를 채운 뒤 멈춘다
		GrassStartupRefillService.Summary summary = service.refillMissing(() -> checks.incrementAndGet() > 1);

		assertThat(summary.stopped()).isTrue();
		assertThat(summary.grassFilled()).isEqualTo(1);
		verify(grass).getOrFetch(1, 101L, "one");
		verify(history, never()).refresh(anyLong(), any(), anyString());
		verify(grass, never()).getOrFetch(2, 102L, "two");
	}

}
