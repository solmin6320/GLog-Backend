package com.jandilog.chat.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.domain.TeamRepoLink;

public interface TeamRepoLinkRepository extends JpaRepository<TeamRepoLink, Long> {

	List<TeamRepoLink> findByTeamIdOrderByIdAsc(long teamId);

	// 팀 삭제 때 그 팀의 레포 연결을 지운다 (DB명세서 4-4 6번)
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("delete from TeamRepoLink l where l.teamId = :teamId")
	int deleteByTeamId(@Param("teamId") long teamId);

}
