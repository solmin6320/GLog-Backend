package com.jandilog.team.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.team.domain.Team;

import jakarta.persistence.LockModeType;

public interface TeamRepository extends JpaRepository<Team, Long> {

	// 삭제되지 않은 팀의 id만 읽는다. 엔티티를 영속성 컨텍스트에 올리지 않아야 뒤따르는 팀 행 잠금이 최신 값을 읽는다
	@Query("select t.id from Team t where t.inviteCode = :inviteCode and t.deletedAt is null")
	Optional<Long> findAliveIdByInviteCode(@Param("inviteCode") String inviteCode);

	boolean existsByInviteCode(String inviteCode);

	// 팀 행 잠금. 참가·탈퇴·추방·위임·삭제·초대처럼 팀 소속을 바꾸는 흐름은 모두 이 잠금부터 잡아 팀 하나씩 직렬화한다
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select t from Team t where t.id = :id")
	Optional<Team> findByIdForUpdate(@Param("id") long id);

	// 팀 행 공유 잠금(FOR SHARE). 판정 저장·미달 정정이 회원 락보다 먼저 잡아 팀 삭제·추방과 팀 → 회원 순서로 직렬화한다
	@Lock(LockModeType.PESSIMISTIC_READ)
	@Query("select t from Team t where t.id = :id")
	Optional<Team> findByIdForShare(@Param("id") long id);

	List<Team> findByIdIn(Collection<Long> ids);

	// 그 회원이 팀장인 삭제되지 않은 팀 id, 오름차순 (이용 정지 때 팀 행을 이 순서로 잠근다)
	@Query("select t.id from Team t where t.leaderId = :memberId and t.deletedAt is null order by t.id")
	List<Long> findAliveIdsByLeaderId(@Param("memberId") long memberId);

	// 공개이고 삭제되지 않은 팀의 이름. 글에 붙는 팀 이름표용 (비공개·삭제된 팀은 빠진다)
	@Query("select t from Team t where t.id in :ids and t.deletedAt is null and t.publicTeam = true")
	List<Team> findPublicAlive(@Param("ids") Collection<Long> ids);

	// 관리자 전체 팀 목록 첫 페이지: 삭제되지 않은 팀, 최근 만든 순 (Q-18)
	@Query("select t from Team t where t.deletedAt is null order by t.createdAt desc, t.id desc")
	List<Team> findAlivePage(Pageable pageable);

	// 관리자 전체 팀 목록 다음 페이지, 커서(만든 시각, id) 뒤부터
	@Query("""
			select t from Team t
			where t.deletedAt is null
			  and (t.createdAt < :createdAt or (t.createdAt = :createdAt and t.id < :id))
			order by t.createdAt desc, t.id desc
			""")
	List<Team> findAlivePageAfter(@Param("createdAt") LocalDateTime createdAt, @Param("id") long id,
			Pageable pageable);

}
