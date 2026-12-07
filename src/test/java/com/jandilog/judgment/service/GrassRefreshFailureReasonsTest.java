package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;

// 새벽 잔디 갱신은 실패 수와 함께 사유·HTTP 상태 분포를 센다(토큰·본문 없이)
class GrassRefreshFailureReasonsTest {

	@Test
	void 실패_사유를_사유와_상태별로_센다() {
		JudgmentSourceRepository sources = mock(JudgmentSourceRepository.class);
		GrassCacheService grass = mock(GrassCacheService.class);
		WeeklyJudgmentBatchService batch = new WeeklyJudgmentBatchService(sources,
				mock(WeeklyJudgmentRepository.class), mock(MemberJudgmentService.class), grass, Clock.systemUTC());
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "a", 1L), new MemberRef(2, "b", 2L),
				new MemberRef(3, "c", 3L), new MemberRef(4, "d", 4L), new MemberRef(5, "e", 5L)));
		when(grass.refresh(1, 1L, "a"))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, 401, "GitHub 응답 상태 401", null));
		when(grass.refresh(2, 2L, "b"))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, 401, "GitHub 응답 상태 401", null));
		when(grass.refresh(3, 3L, "c")).thenThrow(new GrassFetchException(HoldReason.API_ERROR, "GitHub 통신에 실패했어요"));
		when(grass.refresh(4, 4L, "d")).thenThrow(new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "다른 계정"));

		WeeklyJudgmentBatchService.GrassRefreshSummary summary = batch.refreshGrass();

		assertThat(summary.total()).isEqualTo(5);
		assertThat(summary.refreshed()).isEqualTo(1);
		assertThat(summary.failed()).isEqualTo(4);
		assertThat(summary.failureReasons())
				.isEqualTo(Map.of("API_ERROR/401", 2, "API_ERROR", 1, "IDENTITY_MISMATCH", 1));
	}

}
