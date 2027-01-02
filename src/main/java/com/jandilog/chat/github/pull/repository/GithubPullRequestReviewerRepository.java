package com.jandilog.chat.github.pull.repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.jandilog.chat.github.pull.domain.GithubPullRequestReviewer;

public interface GithubPullRequestReviewerRepository extends JpaRepository<GithubPullRequestReviewer, Long> {

	List<GithubPullRequestReviewer> findByPullRequestIdOrderByIdAsc(long pullRequestId);

	List<GithubPullRequestReviewer> findByPullRequestIdInOrderByIdAsc(Collection<Long> pullRequestIds);

	// 내가 지금 속한 팀에서 나에게 부탁한 것, 오래된 순. 커서(시각, id) 뒤부터
	@Query("""
			select r from GithubPullRequestReviewer r
			join GithubPullRequest p on p.id = r.pullRequestId
			join TeamRepoLink l on l.id = p.linkId
			join TeamMember tm on tm.teamId = l.teamId and tm.memberId = :memberId and tm.leftAt is null
			where r.githubTeam = false and r.githubId = :githubId and p.lastSeenAt >= :seenAfter
			  and (r.requestedAt > :time or (r.requestedAt = :time and r.id > :id))
			order by r.requestedAt, r.id
			""")
	List<GithubPullRequestReviewer> findMine(@Param("memberId") long memberId, @Param("githubId") long githubId,
			@Param("seenAfter") LocalDateTime seenAfter, @Param("time") LocalDateTime time, @Param("id") long id,
			Pageable pageable);

	@Query("""
			select count(r) from GithubPullRequestReviewer r
			join GithubPullRequest p on p.id = r.pullRequestId
			join TeamRepoLink l on l.id = p.linkId
			join TeamMember tm on tm.teamId = l.teamId and tm.memberId = :memberId and tm.leftAt is null
			where r.githubTeam = false and r.githubId = :githubId and p.lastSeenAt >= :seenAfter
			""")
	long countMine(@Param("memberId") long memberId, @Param("githubId") long githubId,
			@Param("seenAfter") LocalDateTime seenAfter);

	// 부탁받은 지 오래됐고 아직 알리지 않은 사람
	@Query("""
			select r from GithubPullRequestReviewer r
			join GithubPullRequest p on p.id = r.pullRequestId
			where r.githubTeam = false and r.overdueNotifiedAt is null and r.requestedAt <= :requestedBefore
			  and p.lastSeenAt >= :seenAfter
			order by r.requestedAt, r.id
			""")
	List<GithubPullRequestReviewer> findOverdue(@Param("requestedBefore") LocalDateTime requestedBefore,
			@Param("seenAfter") LocalDateTime seenAfter, Pageable pageable);

	@Modifying(flushAutomatically = true, clearAutomatically = true)
	@Query("update GithubPullRequestReviewer r set r.overdueNotifiedAt = :now where r.id in :ids")
	int markOverdueNotified(@Param("ids") Collection<Long> ids, @Param("now") LocalDateTime now);

}
