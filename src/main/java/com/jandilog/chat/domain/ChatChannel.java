package com.jandilog.chat.domain;

import java.time.LocalDateTime;
import java.util.Locale;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// V6 chat_channel 매핑 (DB명세서 1-17). 채널은 실제로 지운다. name_key는 대소문자 무시 중복 검사용
@Entity
@Table(name = "chat_channel")
public class ChatChannel {

	public static final String DEFAULT_NAME = "일반";

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "team_id", nullable = false, updatable = false)
	private long teamId;

	@Column(nullable = false, length = 20)
	private String name;

	@Column(name = "name_key", nullable = false, length = 80)
	private String nameKey;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	protected ChatChannel() {
	}

	public static ChatChannel create(long teamId, String name, LocalDateTime now) {
		ChatChannel channel = new ChatChannel();
		channel.teamId = teamId;
		channel.rename(name);
		channel.createdAt = now;
		return channel;
	}

	public static String keyOf(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

	public void rename(String name) {
		this.name = name;
		this.nameKey = keyOf(name);
	}

	public Long getId() {
		return id;
	}

	public long getTeamId() {
		return teamId;
	}

	public String getName() {
		return name;
	}

	public String getNameKey() {
		return nameKey;
	}

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

}
