package com.jandilog.exemption.repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.WeeklyJudgment;

// 면제·정정이 판정 행을 찾는 조회. 회원 락을 잡기 전에 대상 회원만 먼저 알아내야 해서 엔티티가 아닌 id를 돌려준다.
// WeeklyJudgmentRepository는 건드리지 않으려고 따로 둔다
public interface JudgmentLookupRepository extends Repository<WeeklyJudgment, Long> {

	@Query("select j.memberId from WeeklyJudgment j where j.id = :id")
	Optional<Long> findMemberIdById(@Param("id") long id);

	// 회원들의 확정된 판정(보류 제외). 개인 면제를 아직 취소할 수 있는지 볼 때 쓴다
	@Query("select j from WeeklyJudgment j where j.memberId in :memberIds and j.weekStart in :weeks and j.status <> com.jandilog.judgment.domain.JudgmentStatus.HOLD")
	List<WeeklyJudgment> findConfirmed(@Param("memberIds") Collection<Long> memberIds,
			@Param("weeks") Collection<LocalDate> weeks);

	// 면제 기간 때문에 면제인 그 주 판정, 회원 id 오름차순
	@Query("""
			select j from WeeklyJudgment j
			where j.weekStart = :weekStart and j.status = com.jandilog.judgment.domain.JudgmentStatus.EXEMPT
			  and j.skipReason = com.jandilog.judgment.domain.SkipReason.EXEMPTION_PERIOD
			order by j.memberId
			""")
	List<WeeklyJudgment> findExemptByPeriod(@Param("weekStart") LocalDate weekStart);

	// 그 주에 지정한 상태인 판정의 회원 id, 오름차순(여러 회원을 잠글 때 순서를 고정해 교착을 피한다)
	@Query("select j.memberId from WeeklyJudgment j where j.weekStart = :weekStart and j.status in :statuses order by j.memberId")
	List<Long> findMemberIdsByWeekAndStatusIn(@Param("weekStart") LocalDate weekStart,
			@Param("statuses") Collection<JudgmentStatus> statuses);

}
