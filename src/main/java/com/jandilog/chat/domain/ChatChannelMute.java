package com.jandilog.chat.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

// V6 chat_channel_mute 매핑 (DB명세서 1-19). 행이 있으면 그 채널 알림을 끈 것
@Entity
@Table(name = "chat_channel_mute")
@IdClass(ChatMemberKey.class)
public class ChatChannelMute {

	@Id
	@Column(name = "channel_id")
	private Long channelId;

	@Id
	@Column(name = "member_id")
	private Long memberId;

	@Column(name = "created_at", nullable = false, updatable = false)
	private LocalDateTime createdAt;

	protected ChatChannelMute() {
	}

	public static ChatChannelMute of(long channelId, long memberId, LocalDateTime now) {
		ChatChannelMute mute = new ChatChannelMute();
		mute.channelId = channelId;
		mute.memberId = memberId;
		mute.createdAt = now;
		return mute;
	}

	public Long getChannelId() {
		return channelId;
	}

	public Long getMemberId() {
		return memberId;
	}

	public LocalDateTime getCreatedAt() {
		return createdAt;
	}

}
