package com.jandilog.chat.repository;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.TeamRepoLink;

import jakarta.persistence.LockModeType;

public interface TeamRepoLinkRepository extends JpaRepository<TeamRepoLink, Long> {

	List<TeamRepoLink> findByTeamIdOrderByIdAsc(long teamId);

	long countByTeamId(long teamId);

	// 회원이 지금 속한 모든 팀의 연결
	@Query("""
			select l from TeamRepoLink l
			join TeamMember tm on tm.teamId = l.teamId and tm.memberId = :memberId and tm.leftAt is null
			""")
	List<TeamRepoLink> findOfCurrentTeams(@Param("memberId") long memberId);

	// 연결의 팀 id만 읽는다. 엔티티를 영속성 컨텍스트에 올리지 않아 뒤의 잠금 조회가 최신 행을 읽는다
	@Query("select l.teamId from TeamRepoLink l where l.id = :id")
	Optional<Long> findTeamIdById(@Param("id") long id);

	// 연결 행 쓰기 잠금. 비밀값 재발급을 한 번에 하나씩 해서 응답한 값과 저장된 값을 맞춘다 (C-17)
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select l from TeamRepoLink l where l.id = :id")
	Optional<TeamRepoLink> findByIdForUpdate(@Param("id") long id);

	// 같은 팀에 같은 레포(대소문자 무시) 연결이 있는가. repoKey는 소문자
	@Query("select count(l) > 0 from TeamRepoLink l where l.teamId = :teamId and lower(l.repoFullName) = :repoKey")
	boolean existsByTeamIdAndRepoKey(@Param("teamId") long teamId, @Param("repoKey") String repoKey);

	// 팀 삭제 때 그 팀의 레포 연결을 지운다 (DB명세서 4-4 6번)
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("delete from TeamRepoLink l where l.teamId = :teamId")
	int deleteByTeamId(@Param("teamId") long teamId);

}
