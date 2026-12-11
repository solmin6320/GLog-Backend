package com.jandilog.chat.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

// V6 chat_read_state 매핑 (DB명세서 1-18). 마지막으로 읽은 최상위 메시지의 Mongo _id
@Entity
@Table(name = "chat_read_state")
@IdClass(ChatMemberKey.class)
public class ChatReadState {

	@Id
	@Column(name = "channel_id")
	private Long channelId;

	@Id
	@Column(name = "member_id")
	private Long memberId;

	@Column(name = "last_read_message_id", nullable = false, length = 24)
	private String lastReadMessageId;

	@Column(name = "updated_at", nullable = false)
	private LocalDateTime updatedAt;

	protected ChatReadState() {
	}

	public static ChatReadState of(long channelId, long memberId, String lastReadMessageId, LocalDateTime now) {
		ChatReadState state = new ChatReadState();
		state.channelId = channelId;
		state.memberId = memberId;
		state.lastReadMessageId = lastReadMessageId;
		state.updatedAt = now;
		return state;
	}

	public Long getChannelId() {
		return channelId;
	}

	public Long getMemberId() {
		return memberId;
	}

	public String getLastReadMessageId() {
		return lastReadMessageId;
	}

	public LocalDateTime getUpdatedAt() {
		return updatedAt;
	}

}
