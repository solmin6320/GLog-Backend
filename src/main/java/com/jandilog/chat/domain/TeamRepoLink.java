package com.jandilog.chat.domain;

import java.time.LocalDateTime;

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

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

}
