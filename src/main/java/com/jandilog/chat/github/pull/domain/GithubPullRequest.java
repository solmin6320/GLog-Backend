package com.jandilog.chat.github.pull.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import com.jandilog.chat.github.pull.service.PullRequestSnapshot;

// V14 github_pull_request 매핑 (DB명세서 1-23). 웹훅으로 받은 PR의 지금 상태
@Entity
@Table(name = "github_pull_request")
public class GithubPullRequest {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "link_id", nullable = false, updatable = false)
	private long linkId;

	@Column(name = "number", nullable = false, updatable = false)
	private int number;

	@Column(name = "title", nullable = false, length = 100)
	private String title;

	@Column(name = "author_login", nullable = false, length = 39)
	private String authorLogin;

	@Column(name = "author_github_id", nullable = false)
	private long authorGithubId;

	@Column(name = "reviewable", nullable = false)
	private boolean reviewable;

	@Column(name = "opened_at", nullable = false)
	private LocalDateTime openedAt;

	@Column(name = "reviewed_at")
	private LocalDateTime reviewedAt;

	@Column(name = "waiting_since")
	private LocalDateTime waitingSince;

	@Column(name = "github_updated_at", nullable = false)
	private LocalDateTime githubUpdatedAt;

	@Column(name = "last_seen_at", nullable = false)
	private LocalDateTime lastSeenAt;

	protected GithubPullRequest() {
	}

	public static GithubPullRequest create(long linkId, PullRequestSnapshot snapshot, LocalDateTime now) {
		GithubPullRequest pull = new GithubPullRequest();
		pull.linkId = linkId;
		pull.number = snapshot.number();
		pull.openedAt = snapshot.createdAt();
		pull.reviewable = snapshot.reviewable();
		pull.update(snapshot, now);
		return pull;
	}

	// 본문의 상태로 바꾼다. 초안을 풀었거나 다시 열었으면 그때부터 기다린다
	public void update(PullRequestSnapshot snapshot, LocalDateTime now) {
		if (snapshot.reviewable() && !reviewable) {
			openedAt = now;
		}
		title = snapshot.title();
		authorLogin = snapshot.authorLogin();
		authorGithubId = snapshot.authorGithubId();
		reviewable = snapshot.reviewable();
		githubUpdatedAt = snapshot.updatedAt();
		lastSeenAt = now;
	}

	// 저장한 상태보다 먼저 일어난 일인가
	public boolean isNewerThan(PullRequestSnapshot snapshot) {
		return githubUpdatedAt.isAfter(snapshot.updatedAt());
	}

	public void markReviewed(LocalDateTime now) {
		if (reviewedAt == null) {
			reviewedAt = now;
		}
	}

	// 가장 먼저 부탁한 시각(없으면 null)으로 기다리기 시작한 시각을 다시 정한다
	public void refreshWaiting(LocalDateTime firstRequestedAt) {
		if (!reviewable) {
			waitingSince = null;
		} else if (firstRequestedAt != null) {
			waitingSince = firstRequestedAt;
		} else {
			waitingSince = reviewedAt == null ? openedAt : null;
		}
	}

	public Long getId() {
		return id;
	}

	public long getLinkId() {
		return linkId;
	}

	public int getNumber() {
		return number;
	}

	public String getTitle() {
		return title;
	}

	public String getAuthorLogin() {
		return authorLogin;
	}

	public long getAuthorGithubId() {
		return authorGithubId;
	}

	public boolean isReviewable() {
		return reviewable;
	}

	public LocalDateTime getWaitingSince() {
		return waitingSince;
	}

}
