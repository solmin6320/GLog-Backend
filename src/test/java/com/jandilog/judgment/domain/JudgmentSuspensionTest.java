package com.jandilog.judgment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.jandilog.profile.dto.ProfileJudgmentResult;
import com.jandilog.profile.dto.ProfileJudgmentWeek;

// 이용 정지 주의 판정 제외 순서와 프로필 이력 표시 (기능명세서 9장 '회원 관리', 2026-12-14)
class JudgmentSuspensionTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate WEEK = LocalDate.of(2026, 9, 28);
	private static final LocalDateTime LONG_AGO = LocalDateTime.of(2025, 1, 1, 9, 0);

	private final JudgmentCalculator calculator = new JudgmentCalculator(
			Clock.fixed(LocalDateTime.of(2026, 10, 5, 7, 0).atZone(KST).toInstant(), KST));

	private static GrassLookup fullGrass() {
		Map<LocalDate, Boolean> days = new java.util.HashMap<>();
		for (int i = 0; i < 7; i++) {
			days.put(WEEK.plusDays(i), true);
		}
		return GrassLookup.available(days);
	}

	private static JudgmentInput input(Set<Long> teams, LocalDateTime firstJoined, boolean exemptionPeriod,
			boolean personalExemption, GrassLookup grass, boolean suspended) {
		return new JudgmentInput(WEEK, teams, firstJoined, exemptionPeriod, personalExemption, grass,
				Map.of(WEEK, 1), suspended);
	}

	@Test
	void 그_주에_정지된_적이_있으면_활동과_상관없이_제외_SUSPENDED다() {
		JudgmentResult result = calculator.judge(input(Set.of(1L), LONG_AGO, false, false, fullGrass(), true));

		assertThat(result.status()).isEqualTo(JudgmentStatus.EXCLUDED);
		assertThat(result.skipReason()).isEqualTo(SkipReason.SUSPENDED);
		assertThat(result.verifiedDays()).isNull();
		assertThat(result.days()).isEmpty();
		assertThat(result.warningRequired()).isFalse();
	}

	@Test
	void 정지_주는_잔디를_조회하지_않아도_판정된다() {
		JudgmentResult result = calculator.judge(input(Set.of(1L), LONG_AGO, false, false, null, true));

		assertThat(result.skipReason()).isEqualTo(SkipReason.SUSPENDED);
	}

	@Test
	void 잔디_조회가_실패해도_정지_주는_보류가_아니라_제외다() {
		JudgmentResult result = calculator.judge(
				input(Set.of(1L), LONG_AGO, false, false, GrassLookup.failed(HoldReason.API_ERROR), true));

		assertThat(result.status()).isEqualTo(JudgmentStatus.EXCLUDED);
		assertThat(result.skipReason()).isEqualTo(SkipReason.SUSPENDED);
	}

	@Test
	void 팀_없음이_정지보다_먼저이고_정지는_첫_참가_주와_면제보다_먼저다() {
		assertThat(JudgmentCalculator.skipReason(input(Set.of(), LONG_AGO, true, true, null, true)))
				.isEqualTo(SkipReason.NO_TEAM);
		assertThat(JudgmentCalculator.skipReason(input(Set.of(1L), WEEK.atTime(9, 0), true, true, null, true)))
				.isEqualTo(SkipReason.SUSPENDED);
		assertThat(JudgmentCalculator.skipReason(input(Set.of(1L), LONG_AGO, true, false, null, true)))
				.isEqualTo(SkipReason.SUSPENDED);
		assertThat(JudgmentCalculator.skipReason(input(Set.of(1L), LONG_AGO, false, true, null, true)))
				.isEqualTo(SkipReason.SUSPENDED);
	}

	@Test
	void 정지되지_않은_주는_기존_순서대로_판정된다() {
		assertThat(JudgmentCalculator.skipReason(input(Set.of(1L), WEEK.atTime(9, 0), false, false, null, false)))
				.isEqualTo(SkipReason.FIRST_WEEK);
		assertThat(calculator.judge(input(Set.of(1L), LONG_AGO, false, false, fullGrass(), false)).status())
				.isEqualTo(JudgmentStatus.PASS);
	}

	@Test
	void 프로필_판정_이력은_정지_제외_주를_사유_없는_제외로_보이고_첫_참가_주_사유는_그대로_보인다() {
		LocalDateTime judgedAt = LocalDateTime.of(2026, 10, 5, 7, 0);
		ProfileJudgmentWeek suspended = ProfileJudgmentWeek
				.from(WeeklyJudgment.of(1L, WEEK, JudgmentResult.skipped(SkipReason.SUSPENDED, judgedAt)));
		ProfileJudgmentWeek firstWeek = ProfileJudgmentWeek
				.from(WeeklyJudgment.of(1L, WEEK, JudgmentResult.skipped(SkipReason.FIRST_WEEK, judgedAt)));

		assertThat(suspended.result()).isEqualTo(ProfileJudgmentResult.EXCLUDED);
		assertThat(suspended.skipReason()).isNull();
		assertThat(suspended.verifiedDays()).isNull();
		assertThat(suspended.onHold()).isFalse();
		assertThat(firstWeek.skipReason()).isEqualTo(SkipReason.FIRST_WEEK);
		assertThat(List.of(suspended.weekStart(), suspended.weekEnd())).containsExactly("2026-09-28", "2026-10-04");
	}

}
