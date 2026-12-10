package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.jandilog.judgment.repository.JudgmentHistoryRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.WeeklyJudgmentBatchService.JudgmentSummary;

// 빈 판정 채우기의 주 범위 (Q-16): 판정 이력의 가장 이른 주 ~ 가장 최근 주 안에서, 조회 한도 안이고 판정할 때가 지난 주만
class JudgmentGapServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate MONDAY = LocalDate.of(2026, 10, 5);

	private final WeeklyJudgmentBatchService batch = mock(WeeklyJudgmentBatchService.class);
	private final WeeklyJudgmentRepository judgments = mock(WeeklyJudgmentRepository.class);
	private final JudgmentRecordService records = mock(JudgmentRecordService.class);

	private List<LocalDate> judgedWeeks(Optional<LocalDate> earliest, Optional<LocalDate> latest, LocalDateTime now) {
		List<LocalDate> weeks = new ArrayList<>();
		when(judgments.findEarliestWeekStart()).thenReturn(earliest);
		when(batch.judgeTeamMembersWithoutJudgment(any())).then(invocation -> {
			weeks.add(invocation.getArgument(0));
			return new JudgmentSummary(1, 1, 0, 0, 0, 0);
		});
		JudgmentHistoryRepository history = () -> latest;
		Clock clock = Clock.fixed(now.atZone(KST).toInstant(), KST);
		new JudgmentGapService(batch, history, judgments, records, clock).fillGaps();
		return weeks;
	}

	@Test
	void 판정_이력이_없는_새_DB에서는_아무_주도_판정하지_않는다() {
		assertThat(judgedWeeks(Optional.empty(), Optional.empty(), MONDAY.atTime(8, 0))).isEmpty();
		verify(batch, never()).judgeTeamMembersWithoutJudgment(any());
	}

	@Test
	void 가장_이른_판정_주_앞으로는_가지_않는다() {
		LocalDateTime now = MONDAY.plusWeeks(4).atTime(8, 0);
		assertThat(judgedWeeks(Optional.of(MONDAY.plusWeeks(1)), Optional.of(MONDAY.plusWeeks(3)), now))
				.containsExactly(MONDAY.plusWeeks(1), MONDAY.plusWeeks(2), MONDAY.plusWeeks(3));
	}

	@Test
	void 가장_최근_판정_주_뒤는_기동_시_보충의_몫이라_채우지_않는다() {
		LocalDateTime now = MONDAY.plusWeeks(6).atTime(8, 0);
		assertThat(judgedWeeks(Optional.of(MONDAY), Optional.of(MONDAY.plusWeeks(2)), now))
				.containsExactly(MONDAY, MONDAY.plusWeeks(1), MONDAY.plusWeeks(2));
	}

	@Test
	void 월요일_7시_전에는_직전_주를_채우지_않고_7시부터_채운다() {
		Optional<LocalDate> earliest = Optional.of(MONDAY);
		Optional<LocalDate> latest = Optional.of(MONDAY.plusWeeks(3));
		assertThat(judgedWeeks(earliest, latest, MONDAY.plusWeeks(4).atTime(6, 59)))
				.containsExactly(MONDAY, MONDAY.plusWeeks(1), MONDAY.plusWeeks(2));
	}

	@Test
	void 조회_한도_밖의_주는_채우지_않는다() {
		LocalDateTime now = MONDAY.plusWeeks(12).atTime(8, 0);
		List<LocalDate> weeks = judgedWeeks(Optional.of(MONDAY), Optional.of(MONDAY.plusWeeks(11)), now);
		assertThat(weeks.get(0)).isEqualTo(MONDAY.plusWeeks(4));
		assertThat(weeks).last().isEqualTo(MONDAY.plusWeeks(11));
	}

}
