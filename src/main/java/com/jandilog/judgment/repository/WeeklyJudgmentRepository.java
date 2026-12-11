package com.jandilog.judgment.repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.WeeklyJudgment;

public interface WeeklyJudgmentRepository extends JpaRepository<WeeklyJudgment, Long> {

	Optional<WeeklyJudgment> findByMemberIdAndWeekStart(long memberId, LocalDate weekStart);

	// 회원의 전체 판정 이력, 오래된 주부터. 경고 재계산이 처음부터 훑는 입력이다
	List<WeeklyJudgment> findByMemberIdOrderByWeekStartAsc(long memberId);

	// 여러 회원의 전체 판정 이력을 한 번에 (uk_judgment)
	List<WeeklyJudgment> findByMemberIdIn(Collection<Long> memberIds);

	// 자동 재시도 대상: 보류이고 사유가 API 오류이며 횟수가 남은 건
	List<WeeklyJudgment> findByStatusAndHoldReasonAndRetryCountLessThanOrderByWeekStartAscMemberIdAsc(
			JudgmentStatus status, HoldReason holdReason, int retryCount);

	// 사람이 봐야 하는 보류: 자동 재시도가 소진됐거나 아이디 불일치(재로그인 필요). 재시도가 남은 건은 올리지 않는다
	@Query("""
			select j from WeeklyJudgment j
			where j.status = :hold and (j.holdReason = :mismatch or j.retryCount >= :maxRetries)
			order by j.weekStart asc, j.memberId asc
			""")
	List<WeeklyJudgment> findManualHolds(@Param("hold") JudgmentStatus hold, @Param("mismatch") HoldReason mismatch,
			@Param("maxRetries") int maxRetries);

	// 한 회원의 사유별 보류 가운데 기준 주 이후, 오래된 주부터. 재로그인 재판정 대상이다 (Q-S06)
	List<WeeklyJudgment> findByMemberIdAndStatusAndHoldReasonAndWeekStartGreaterThanEqualOrderByWeekStartAsc(
			long memberId, JudgmentStatus status, HoldReason holdReason, LocalDate weekStart);

	// 판정 이력이 있는 가장 이른 주차 월요일. 빈 판정 채우기가 이보다 앞 주로 가지 않는다 (Q-16)
	@Query("select min(j.weekStart) from WeeklyJudgment j")
	Optional<LocalDate> findEarliestWeekStart();

	// 조회 한도 밖 주의 보류. 정리할 대상이다 (API 오류는 면제 Q-15, 아이디 불일치는 미달 Q-S02)
	@Query("""
			select j from WeeklyJudgment j
			where j.status = com.jandilog.judgment.domain.JudgmentStatus.HOLD
			  and j.weekStart < :earliestDay
			order by j.weekStart asc, j.memberId asc
			""")
	List<WeeklyJudgment> findExpiredHolds(@Param("earliestDay") LocalDate earliestDay);

	// 내 판정 이력: 기준 주차보다 이전 주를 최근 주부터 (커서 기반 페이지)
	List<WeeklyJudgment> findByMemberIdAndWeekStartLessThanOrderByWeekStartDesc(long memberId, LocalDate before,
			Pageable pageable);

}
