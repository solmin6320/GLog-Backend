package com.jandilog.chat.domain;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// V6 team_repo_link 매핑 (DB명세서 1-20). 웹훅 비밀값은 평문, 팀장이 재발급할 수 있다 (2026-12-10 사용자 결정)
@Entity
@Table(name = "team_repo_link")
public class TeamRepoLink {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "team_id", nullable = false, updatable = false)
	private long teamId;

	@Column(name = "channel_id", nullable = false)
	private long channelId;

	@Column(name = "repo_full_name", nullable = false, length = 140, updatable = false)
	private String repoFullName;

	@Column(name = "webhook_secret", nullable = false, length = 64)
	private String webhookSecret;

	@Column(name = "created_by", nullable = false, updatable = false)
	private long createdBy;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	@Column(name = "news_issue", nullable = false)
	private boolean newsIssue = true;

	@Column(name = "news_pull_request", nullable = false)
	private boolean newsPullRequest = true;

	@Column(name = "news_release", nullable = false)
	private boolean newsRelease = true;

	@Column(name = "news_deployment", nullable = false)
	private boolean newsDeployment = true;

	@Column(name = "pull_request_seen_at")
	private LocalDateTime pullRequestSeenAt;

	protected TeamRepoLink() {
	}

	public static TeamRepoLink create(long teamId, long channelId, String repoFullName, String webhookSecret,
			long createdBy, LocalDateTime now) {
		TeamRepoLink link = new TeamRepoLink();
		link.teamId = teamId;
		link.channelId = channelId;
		link.repoFullName = repoFullName;
		link.webhookSecret = webhookSecret;
		link.createdBy = createdBy;
		link.createdAt = now;
		return link;
	}

	public void changeChannel(long channelId) {
		this.channelId = channelId;
	}

	// 비밀값을 바꾼다. 옛 값으로 서명한 웹훅은 바로 401이 된다
	public void regenerateSecret(String webhookSecret) {
		this.webhookSecret = webhookSecret;
	}

	// 채팅방에 올릴 소식 종류를 고른 것으로 바꾼다
	public void changeNews(Collection<RepoNewsKind> kinds) {
		newsIssue = kinds.contains(RepoNewsKind.ISSUE);
		newsPullRequest = kinds.contains(RepoNewsKind.PULL_REQUEST);
		newsRelease = kinds.contains(RepoNewsKind.RELEASE);
		newsDeployment = kinds.contains(RepoNewsKind.DEPLOYMENT);
	}

	public boolean posts(RepoNewsKind kind) {
		return switch (kind) {
			case ISSUE -> newsIssue;
			case PULL_REQUEST -> newsPullRequest;
			case RELEASE -> newsRelease;
			case DEPLOYMENT -> newsDeployment;
		};
	}

	public List<RepoNewsKind> newsKinds() {
		List<RepoNewsKind> kinds = new ArrayList<>(List.of(RepoNewsKind.values()));
		kinds.removeIf(kind -> !posts(kind));
		return kinds;
	}

	// PR 소식을 처음 받은 시각만 적는다
	public void markPullRequestSeen(LocalDateTime now) {
		if (pullRequestSeenAt == null) {
			pullRequestSeenAt = now;
		}
	}

	public Long getId() {
		return id;
	}

	public long getTeamId() {
		return teamId;
	}

	public long getChannelId() {
		return channelId;
	}

	public String getRepoFullName() {
		return repoFullName;
	}

	public String getWebhookSecret() {
		return webhookSecret;
	}

	public long getCreatedBy() {
		return createdBy;
	}

	public LocalDateTime getPullRequestSeenAt() {
		return pullRequestSeenAt;
	}

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

}
