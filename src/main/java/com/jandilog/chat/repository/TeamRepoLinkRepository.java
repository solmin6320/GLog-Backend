package com.jandilog.chat.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.TeamRepoLink;

public interface TeamRepoLinkRepository extends JpaRepository<TeamRepoLink, Long> {

	List<TeamRepoLink> findByTeamIdOrderByIdAsc(long teamId);

	// 같은 팀에 같은 레포(대소문자 무시) 연결이 있는가. repoKey는 소문자
	@Query("select count(l) > 0 from TeamRepoLink l where l.teamId = :teamId and lower(l.repoFullName) = :repoKey")
	boolean existsByTeamIdAndRepoKey(@Param("teamId") long teamId, @Param("repoKey") String repoKey);

	// 팀 삭제 때 그 팀의 레포 연결을 지운다 (DB명세서 4-4 6번)
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("delete from TeamRepoLink l where l.teamId = :teamId")
	int deleteByTeamId(@Param("teamId") long teamId);

}
