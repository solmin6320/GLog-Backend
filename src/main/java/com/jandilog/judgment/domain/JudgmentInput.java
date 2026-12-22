package com.jandilog.judgment.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;

// 한 회원의 한 주를 판정하는 데 필요한 입력. 호출한 쪽이 DB·캐시에서 모아 넘긴다.
// teamIdsInWeek: 대상 주(월 00:00~일 23:59:59)에 하루라도 소속이었던 팀 (Q-04, 2026-12-09 변경)
// firstTeamJoinedAt: member.first_team_joined_at (계정 생애 첫 팀 참가 시각, 없으면 null)
// grass: 잔디 조회 결과. 제외·면제로 건너뛸 주는 조회하지 않으므로 null이어도 된다 (FC-02)
// recordPostCounts: 일자별 기록글 수. is_record이고 삭제되지 않은 글만, 날짜는 written_date (Q-11)
// suspendedInWeek: 대상 주에 하루라도 이용 정지 상태였는가 (기능명세서 9장 '회원 관리')
public record JudgmentInput(
		LocalDate weekStart,
		Set<Long> teamIdsInWeek,
		LocalDateTime firstTeamJoinedAt,
		boolean exemptionPeriod,
		boolean personalExemption,
		GrassLookup grass,
		Map<LocalDate, Integer> recordPostCounts,
		boolean suspendedInWeek) {

	public JudgmentInput {
		if (weekStart == null || !JudgmentWeek.isMonday(weekStart)) {
			throw new IllegalArgumentException("weekStart는 월요일이어야 해요");
		}
		teamIdsInWeek = teamIdsInWeek == null ? Set.of() : Set.copyOf(teamIdsInWeek);
		recordPostCounts = recordPostCounts == null ? Map.of() : Map.copyOf(recordPostCounts);
	}

	// 그 주에 정지된 적이 없는 입력
	public JudgmentInput(LocalDate weekStart, Set<Long> teamIdsInWeek, LocalDateTime firstTeamJoinedAt,
			boolean exemptionPeriod, boolean personalExemption, GrassLookup grass,
			Map<LocalDate, Integer> recordPostCounts) {
		this(weekStart, teamIdsInWeek, firstTeamJoinedAt, exemptionPeriod, personalExemption, grass, recordPostCounts,
				false);
	}

}
