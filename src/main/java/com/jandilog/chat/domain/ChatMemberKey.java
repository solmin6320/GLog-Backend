package com.jandilog.chat.domain;

import java.io.Serializable;
import java.util.Objects;

// chat_read_state·chat_channel_mute의 복합 키 (channel_id, member_id)
public class ChatMemberKey implements Serializable {

	private Long channelId;
	private Long memberId;

	protected ChatMemberKey() {
	}

	public ChatMemberKey(long channelId, long memberId) {
		this.channelId = channelId;
		this.memberId = memberId;
	}

	public Long getChannelId() {
		return channelId;
	}

	public Long getMemberId() {
		return memberId;
	}

	@Override
	public boolean equals(Object other) {
		return other instanceof ChatMemberKey key && Objects.equals(channelId, key.channelId)
				&& Objects.equals(memberId, key.memberId);
	}

	@Override
	public int hashCode() {
		return Objects.hash(channelId, memberId);
	}

}
