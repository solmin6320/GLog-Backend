package com.jandilog.chat.github.pull.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.github.pull.domain.GithubPullRequest;

public interface GithubPullRequestRepository extends JpaRepository<GithubPullRequest, Long> {

	Optional<GithubPullRequest> findByLinkIdAndNumber(long linkId, int number);

	// 리뷰를 기다리는 PR, 오래 기다린 순. 커서(시각, id) 뒤부터
	@Query("""
			select p from GithubPullRequest p
			where p.linkId in :linkIds and p.waitingSince is not null and p.lastSeenAt >= :seenAfter
			  and (p.waitingSince > :time or (p.waitingSince = :time and p.id > :id))
			order by p.waitingSince, p.id
			""")
	List<GithubPullRequest> findWaiting(@Param("linkIds") Collection<Long> linkIds,
			@Param("seenAfter") LocalDateTime seenAfter, @Param("time") LocalDateTime time, @Param("id") long id,
			Pageable pageable);

	// 오래 소식이 없는 PR을 지운다. 리뷰어 행은 DB가 함께 지운다
	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("delete from GithubPullRequest p where p.lastSeenAt < :before")
	int deleteNotSeenSince(@Param("before") LocalDateTime before);

}
