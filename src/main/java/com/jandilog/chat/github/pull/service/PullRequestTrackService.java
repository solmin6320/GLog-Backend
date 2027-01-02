package com.jandilog.chat.github.pull.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.config.GithubNewsProperties;
import com.jandilog.chat.github.pull.domain.GithubPullRequest;
import com.jandilog.chat.github.pull.domain.GithubPullRequestReviewer;
import com.jandilog.chat.github.pull.repository.GithubPullRequestRepository;
import com.jandilog.chat.github.pull.repository.GithubPullRequestReviewerRepository;
import com.jandilog.chat.github.pull.service.PullRequestSnapshot.Reviewer;
import com.jandilog.chat.repository.TeamRepoLinkRepository;
import com.jandilog.notification.domain.NotificationType;

// 웹훅으로 받은 PR의 상태와 리뷰어를 저장한다 (기능명세서 12장 '리뷰 기다리는 PR', DB명세서 1-23 · 1-24)
@Service
public class PullRequestTrackService {

	private final TeamRepoLinkRepository linkRepository;
	private final GithubPullRequestRepository pullRepository;
	private final GithubPullRequestReviewerRepository reviewerRepository;
	private final GithubNewsProperties properties;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	public PullRequestTrackService(TeamRepoLinkRepository linkRepository, GithubPullRequestRepository pullRepository,
			GithubPullRequestReviewerRepository reviewerRepository, GithubNewsProperties properties,
			ApplicationEventPublisher events, Clock clock) {
		this.linkRepository = linkRepository;
		this.pullRepository = pullRepository;
		this.reviewerRepository = reviewerRepository;
		this.properties = properties;
		this.events = events;
		this.clock = clock;
	}

	// 연결 행을 잠가 같은 레포의 소식을 하나씩 처리한다. 그사이 연결이 해제됐으면 아무것도 하지 않는다
	@Transactional
	public void apply(long linkId, PullRequestSnapshot snapshot) {
		TeamRepoLink link = linkRepository.findByIdForUpdate(linkId).orElse(null);
		if (link == null) {
			return;
		}
		LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
		link.markPullRequestSeen(now);
		GithubPullRequest pull = pullRepository.findByLinkIdAndNumber(linkId, snapshot.number()).orElse(null);
		boolean stale = pull != null && pull.isNewerThan(snapshot);
		if (pull == null) {
			pull = pullRepository.save(GithubPullRequest.create(linkId, snapshot, now));
		} else if (!stale) {
			pull.update(snapshot, now);
		}
		if (snapshot.reviewedBy() != null) {
			pull.markReviewed(now);
		}
		List<GithubPullRequestReviewer> reviewers = reviewerRepository.findByPullRequestIdOrderByIdAsc(pull.getId());
		// 늦게 도착한 옛 소식의 리뷰어 목록은 쓰지 않는다
		if (!stale) {
			reviewers = syncReviewers(link, pull, snapshot, reviewers, now);
		}
		pull.refreshWaiting(reviewers.stream().map(GithubPullRequestReviewer::getRequestedAt)
				.min(LocalDateTime::compareTo).orElse(null));
	}

	// 본문의 리뷰어 목록과 같게 맞추고 새로 부탁받은 사람과 끝난 사람의 알림을 맡긴다.
	// 닫혔거나 초안이면 모두 지워, 다시 열거나 초안을 풀 때 새로 부탁한 것으로 본다
	private List<GithubPullRequestReviewer> syncReviewers(TeamRepoLink link, GithubPullRequest pull,
			PullRequestSnapshot snapshot, List<GithubPullRequestReviewer> saved, LocalDateTime now) {
		List<Reviewer> wanted = pull.isReviewable() ? snapshot.reviewers() : List.of();
		List<GithubPullRequestReviewer> gone = new ArrayList<>();
		List<GithubPullRequestReviewer> result = new ArrayList<>();
		for (GithubPullRequestReviewer row : saved) {
			wanted.stream().filter(row::isSame).findFirst().ifPresentOrElse(reviewer -> {
				row.rename(reviewer.name());
				result.add(row);
			}, () -> gone.add(row));
		}
		List<GithubPullRequestReviewer> added = wanted.stream()
				.filter(reviewer -> saved.stream().noneMatch(row -> row.isSame(reviewer)))
				.map(reviewer -> GithubPullRequestReviewer.create(pull.getId(), reviewer, now)).toList();
		reviewerRepository.deleteAll(gone);
		reviewerRepository.saveAll(added);
		result.addAll(added);
		publish(null, link, pull, gone);
		if (properties.enabled()) {
			publish(NotificationType.REVIEW_REQUESTED, link, pull, added);
		}
		return result;
	}

	private void publish(NotificationType type, TeamRepoLink link, GithubPullRequest pull,
			List<GithubPullRequestReviewer> rows) {
		List<Long> people = rows.stream().filter(row -> !row.isGithubTeam())
				.map(GithubPullRequestReviewer::getGithubId).toList();
		if (!people.isEmpty()) {
			events.publishEvent(new ReviewNoticeEvent(type, link.getTeamId(), pull.getId(),
					PullRequestLinks.label(link, pull), PullRequestLinks.url(link, pull), people));
		}
	}

}
