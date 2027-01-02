package com.jandilog.chat.github.pull.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import com.jandilog.chat.github.pull.service.PullRequestSnapshot.Reviewer;

// V14 github_pull_request_reviewer 매핑 (DB명세서 1-24). 부탁받고 아직 리뷰하지 않은 사람이나 GitHub 팀
@Entity
@Table(name = "github_pull_request_reviewer")
public class GithubPullRequestReviewer {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "pull_request_id", nullable = false, updatable = false)
	private long pullRequestId;

	@Column(name = "github_team", nullable = false, updatable = false)
	private boolean githubTeam;

	@Column(name = "github_id", nullable = false, updatable = false)
	private long githubId;

	@Column(name = "name", nullable = false, length = 100)
	private String name;

	@Column(name = "requested_at", nullable = false, updatable = false)
	private LocalDateTime requestedAt;

	@Column(name = "overdue_notified_at")
	private LocalDateTime overdueNotifiedAt;

	protected GithubPullRequestReviewer() {
	}

	public static GithubPullRequestReviewer create(long pullRequestId, Reviewer reviewer, LocalDateTime now) {
		GithubPullRequestReviewer row = new GithubPullRequestReviewer();
		row.pullRequestId = pullRequestId;
		row.githubTeam = reviewer.githubTeam();
		row.githubId = reviewer.githubId();
		row.name = reviewer.name();
		row.requestedAt = now;
		return row;
	}

	public boolean isSame(Reviewer reviewer) {
		return githubTeam == reviewer.githubTeam() && githubId == reviewer.githubId();
	}

	public void rename(String name) {
		this.name = name;
	}

	public Long getId() {
		return id;
	}

	public long getPullRequestId() {
		return pullRequestId;
	}

	public boolean isGithubTeam() {
		return githubTeam;
	}

	public long getGithubId() {
		return githubId;
	}

	public String getName() {
		return name;
	}

	public LocalDateTime getRequestedAt() {
		return requestedAt;
	}

}
