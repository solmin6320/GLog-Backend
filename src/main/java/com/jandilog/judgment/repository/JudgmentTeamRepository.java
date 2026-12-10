package com.jandilog.judgment.repository;

import java.time.LocalDate;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.judgment.domain.JudgmentTeam;

public interface JudgmentTeamRepository extends JpaRepository<JudgmentTeam, JudgmentTeam.Key> {

	List<JudgmentTeam> findByJudgmentId(long judgmentId);

	// 회원·주의 소속 스냅샷 팀 id. 판정 행을 영속성 컨텍스트에 올리지 않고 읽어 락 뒤에 새로 읽게 한다
	@Query("""
			select t.teamId from JudgmentTeam t, WeeklyJudgment j
			where t.judgmentId = j.id and j.memberId = :memberId and j.weekStart = :weekStart
			""")
	List<Long> findTeamIds(@Param("memberId") long memberId, @Param("weekStart") LocalDate weekStart);

}
