package com.jandilog.team.repository;

import java.util.Collection;
import java.util.List;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import com.jandilog.warning.domain.WarningTeam;

// 팀 변동(추방·팀 삭제·재초대 복귀)이 경고의 팀 카테고리를 읽고 바꾸는 조회. warning 패키지의 저장소는 건드리지 않고 따로 둔다
public interface TeamWarningRepository extends Repository<WarningTeam, WarningTeam.Key> {

	// 그 회원의 경고에 붙은 그 팀 카테고리 중 아직 빠지지 않은 것
	@Query("""
			select wt from WarningTeam wt
			where wt.teamId = :teamId and wt.removedAt is null
			  and wt.warningId in (select w.id from Warning w where w.memberId = :memberId)
			""")
	List<WarningTeam> findLiveCategories(@Param("teamId") long teamId, @Param("memberId") long memberId);

	// 그 팀 카테고리 중 이미 빠진 것(추방으로 빠진 카테고리를 되살릴 때)
	@Query("""
			select wt from WarningTeam wt
			where wt.teamId = :teamId and wt.removedAt is not null
			  and wt.warningId in (select w.id from Warning w where w.memberId = :memberId)
			""")
	List<WarningTeam> findRemovedCategories(@Param("teamId") long teamId, @Param("memberId") long memberId);

	// 팀 삭제: 팀원 누구의 경고든 그 팀 카테고리가 붙어 있으면 모두 뺀다 (자진 탈퇴해 경고만 남은 사람 포함)
	@Query("select wt from WarningTeam wt where wt.teamId = :teamId and wt.removedAt is null")
	List<WarningTeam> findLiveCategoriesOfTeam(@Param("teamId") long teamId);

	// 빠지지 않은 카테고리가 남은 경고 id. 여기 없는 경고는 남은 카테고리가 0이라 소프트 삭제한다
	@Query("select distinct wt.warningId from WarningTeam wt where wt.warningId in :warningIds and wt.removedAt is null")
	List<Long> findWarningIdsWithLiveCategory(@Param("warningIds") Collection<Long> warningIds);

	// 그 팀 카테고리가 살아 있는 유효 경고가 있는가. 삭제 표시 없고, 마지막 벌칙 이행 이후 주의 경고만 본다(옛 팀원 포함, S2-06).
	// 이행 기준은 WarningRecalculator.isBeforeBaseline과 같다: 주 끝(다음 월요일 00:00)이 이행 시각 이하면 이행 전 경고
	@Query(value = """
			select exists (
			  select 1 from warning_team wt join warning w on w.id = wt.warning_id
			  where wt.team_id = :teamId and wt.removed_at is null and w.deleted_at is null
			    and not exists (
			      select 1 from penalty_fulfillment pf
			      where pf.member_id = w.member_id and pf.fulfilled_at >= cast(w.week_start + 7 as timestamp)))
			""", nativeQuery = true)
	boolean existsValidWarningOfTeam(@Param("teamId") long teamId);

	// 그 팀 카테고리가 붙은 경고를 가진 회원 id. 팀 삭제 때 재계산할 회원을 모은다
	@Query("""
			select distinct w.memberId from Warning w, WarningTeam wt
			where wt.warningId = w.id and wt.teamId = :teamId and wt.removedAt is null
			""")
	List<Long> findMemberIdsWithLiveCategory(@Param("teamId") long teamId);

}
