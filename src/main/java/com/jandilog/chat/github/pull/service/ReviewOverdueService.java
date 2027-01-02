package com.jandilog.chat.github.pull.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.config.GithubNewsProperties;
import com.jandilog.chat.github.pull.domain.GithubPullRequest;
import com.jandilog.chat.github.pull.domain.GithubPullRequestReviewer;
import com.jandilog.chat.github.pull.repository.GithubPullRequestRepository;
import com.jandilog.chat.github.pull.repository.GithubPullRequestReviewerRepository;
import com.jandilog.chat.repository.TeamRepoLinkRepository;
import com.jandilog.notification.domain.NotificationType;

// 하루가 지나도 리뷰하지 않은 사람에게 한 번 알리고, 오래 소식이 없는 PR을 지운다 (기능명세서 12장)
@Service
public class ReviewOverdueService {

	// 한 번에 알리는 수. 남은 것은 다음 차례에 알린다
	static final int BATCH_SIZE = 200;

	private final GithubPullRequestReviewerRepository reviewerRepository;
	private final GithubPullRequestRepository pullRepository;
	private final TeamRepoLinkRepository linkRepository;
	private final GithubNewsProperties properties;
	private final ApplicationEventPublisher events;
	private final Clock clock;

	public ReviewOverdueService(GithubPullRequestReviewerRepository reviewerRepository,
			GithubPullRequestRepository pullRepository, TeamRepoLinkRepository linkRepository,
			GithubNewsProperties properties, ApplicationEventPublisher events, Clock clock) {
		this.reviewerRepository = reviewerRepository;
		this.pullRepository = pullRepository;
		this.linkRepository = linkRepository;
		this.properties = properties;
		this.events = events;
		this.clock = clock;
	}

	// 알림을 꺼 둔 동안에는 알렸다고 적지 않아, 켠 뒤에 한 번 알린다. 알린 수를 돌려준다
	@Transactional
	public int notifyOverdue() {
		if (!properties.enabled()) {
			return 0;
		}
		LocalDateTime now = now();
		List<GithubPullRequestReviewer> rows = reviewerRepository.findOverdue(now.minus(PullRequestLinks.OVERDUE),
				now.minus(PullRequestLinks.KEEP), PageRequest.of(0, BATCH_SIZE));
		if (rows.isEmpty()) {
			return 0;
		}
		Map<Long, GithubPullRequest> pulls = pullRepository
				.findAllById(rows.stream().map(GithubPullRequestReviewer::getPullRequestId).distinct().toList())
				.stream().collect(Collectors.toMap(GithubPullRequest::getId, Function.identity()));
		Map<Long, TeamRepoLink> links = linkRepository
				.findAllById(pulls.values().stream().map(GithubPullRequest::getLinkId).distinct().toList()).stream()
				.collect(Collectors.toMap(TeamRepoLink::getId, Function.identity()));
		rows.stream().collect(Collectors.groupingBy(GithubPullRequestReviewer::getPullRequestId))
				.forEach((pullId, reviewers) -> {
					GithubPullRequest pull = pulls.get(pullId);
					TeamRepoLink link = links.get(pull.getLinkId());
					events.publishEvent(new ReviewNoticeEvent(NotificationType.REVIEW_OVERDUE, link.getTeamId(), pullId,
							PullRequestLinks.label(link, pull), PullRequestLinks.url(link, pull),
							reviewers.stream().map(GithubPullRequestReviewer::getGithubId).toList()));
				});
		return reviewerRepository.markOverdueNotified(rows.stream().map(GithubPullRequestReviewer::getId).toList(),
				now);
	}

	@Transactional
	public int deleteOld() {
		return pullRepository.deleteNotSeenSince(now().minus(PullRequestLinks.KEEP));
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

}
