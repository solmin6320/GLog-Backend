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
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jandilog.judgment.repository.JudgmentHistoryRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.WeeklyJudgmentBatchService.JudgmentSummary;

// 빈 판정 채우기의 주 범위 (Q-16): 판정 이력의 가장 이른 주 ~ 가장 최근 주 안에서, 조회 한도 안이고 판정할 때가 지난 주만.
// 한도 밖 빈 주 기록의 주 범위 (Q-S04): 같은 이력 범위 안에서 조회 한도 밖 주만, 오래된 순으로 한 번에 4주까지.
// 두 작업 모두 시작할 때 읽은 오늘을 판정에 넘긴다 (Q-S03)
class JudgmentGapServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate MONDAY = LocalDate.of(2026, 10, 5);

	private final WeeklyJudgmentBatchService batch = mock(WeeklyJudgmentBatchService.class);
	private final WeeklyJudgmentRepository judgments = mock(WeeklyJudgmentRepository.class);
	private final JudgmentRecordService records = mock(JudgmentRecordService.class);

	private final List<LocalDate> todays = new ArrayList<>();

	private List<LocalDate> judgedWeeks(Optional<LocalDate> earliest, Optional<LocalDate> latest, LocalDateTime now) {
		return run(earliest, latest, now, Set.of(), false);
	}

	private List<LocalDate> recordedWeeks(Optional<LocalDate> earliest, Optional<LocalDate> latest, LocalDateTime now,
			Set<LocalDate> weeksWithoutTargets) {
		return run(earliest, latest, now, weeksWithoutTargets, true);
	}

	// 넘긴 주마다 대상 회원 1명이 있는 것으로 답한다. weeksWithoutTargets의 주는 대상이 없다
	private List<LocalDate> run(Optional<LocalDate> earliest, Optional<LocalDate> latest, LocalDateTime now,
			Set<LocalDate> weeksWithoutTargets, boolean expired) {
		List<LocalDate> weeks = new ArrayList<>();
		when(judgments.findEarliestWeekStart()).thenReturn(earliest);
		when(batch.judgeTeamMembersWithoutJudgment(any(), any())).then(invocation -> {
			LocalDate week = invocation.getArgument(0);
			weeks.add(week);
			todays.add(invocation.getArgument(1));
			int total = weeksWithoutTargets.contains(week) ? 0 : 1;
			return new JudgmentSummary(total, total, 0, 0, 0, 0);
		});
		JudgmentHistoryRepository history = () -> latest;
		Clock clock = Clock.fixed(now.atZone(KST).toInstant(), KST);
		JudgmentGapService service = new JudgmentGapService(batch, history, judgments, records, clock);
		List<LocalDate> result = expired ? service.recordExpiredGaps() : service.fillGaps();
		if (expired) {
			return result;
		}
		return weeks;
	}

	@Test
	void 판정_이력이_없는_새_DB에서는_아무_주도_판정하지_않는다() {
		assertThat(judgedWeeks(Optional.empty(), Optional.empty(), MONDAY.atTime(8, 0))).isEmpty();
		verify(batch, never()).judgeTeamMembersWithoutJudgment(any(), any());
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

	@Test
	void 빈_판정_채우기는_시작할_때_읽은_오늘을_모든_주의_판정에_넘긴다() {
		LocalDateTime now = MONDAY.plusWeeks(4).atTime(8, 0);
		judgedWeeks(Optional.of(MONDAY), Optional.of(MONDAY.plusWeeks(3)), now);
		assertThat(todays).isNotEmpty().allMatch(now.toLocalDate()::equals);
	}

	// ---- Q-S04 한도 밖 빈 주 기록 ----

	@Test
	void 한도_밖_빈_주_기록은_새_DB에서_아무_주도_보지_않는다() {
		assertThat(recordedWeeks(Optional.empty(), Optional.empty(), MONDAY.atTime(8, 0), Set.of())).isEmpty();
		verify(batch, never()).judgeTeamMembersWithoutJudgment(any(), any());
	}

	@Test
	void 한도_밖_빈_주_기록은_가장_이른_판정_주부터_한도_밖_주까지만_본다() {
		// MONDAY+12주 월요일 08:00: 한도 안의 첫 주는 MONDAY+4주라 한도 밖은 MONDAY+1주~+3주다
		LocalDateTime now = MONDAY.plusWeeks(12).atTime(8, 0);
		assertThat(recordedWeeks(Optional.of(MONDAY.plusWeeks(1)), Optional.of(MONDAY.plusWeeks(11)), now, Set.of()))
				.containsExactly(MONDAY.plusWeeks(1), MONDAY.plusWeeks(2), MONDAY.plusWeeks(3));
		assertThat(todays).allMatch(now.toLocalDate()::equals);
	}

	@Test
	void 한도_밖_빈_주_기록은_한_번에_대상이_있던_4주까지만_하고_대상_없는_주는_세지_않는다() {
		LocalDateTime now = MONDAY.plusWeeks(20).atTime(8, 0);
		List<LocalDate> recorded = recordedWeeks(Optional.of(MONDAY), Optional.of(MONDAY.plusWeeks(19)), now,
				Set.of(MONDAY.plusWeeks(1)));
		assertThat(recorded).containsExactly(MONDAY, MONDAY.plusWeeks(2), MONDAY.plusWeeks(3), MONDAY.plusWeeks(4));
		assertThat(JudgmentGapService.MAX_EXPIRED_WEEKS).isEqualTo(JudgmentCatchUpService.MAX_CATCH_UP_WEEKS);
	}

	@Test
	void 한도_밖_빈_주_기록은_가장_최근_판정_주_뒤로_가지_않는다() {
		LocalDateTime now = MONDAY.plusWeeks(20).atTime(8, 0);
		assertThat(recordedWeeks(Optional.of(MONDAY), Optional.of(MONDAY.plusWeeks(1)), now, Set.of()))
				.containsExactly(MONDAY, MONDAY.plusWeeks(1));
	}

}
