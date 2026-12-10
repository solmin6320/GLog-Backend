package com.jandilog.chat.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

// 채널 토픽(/topic/channels/{channelId})으로 내보내는 소식.
// MESSAGE_CREATED·MESSAGE_UPDATED는 message, MESSAGE_DELETED는 messageId·parentId(목록에서 뺀다),
// THREAD_UPDATED는 최상위 메시지의 messageId·replyCount·lastReplyAt
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatChannelEvent(
		String type,
		String channelId,
		ChatMessageView message,
		String messageId,
		String parentId,
		Integer replyCount,
		String lastReplyAt) {

	public static final String MESSAGE_CREATED = "MESSAGE_CREATED";
	public static final String MESSAGE_UPDATED = "MESSAGE_UPDATED";
	public static final String MESSAGE_DELETED = "MESSAGE_DELETED";
	public static final String THREAD_UPDATED = "THREAD_UPDATED";

	public static ChatChannelEvent created(ChatMessageView message) {
		return new ChatChannelEvent(MESSAGE_CREATED, message.channelId(), message, null, null, null, null);
	}

	public static ChatChannelEvent updated(ChatMessageView message) {
		return new ChatChannelEvent(MESSAGE_UPDATED, message.channelId(), message, null, null, null, null);
	}

	public static ChatChannelEvent deleted(String channelId, String messageId, String parentId) {
		return new ChatChannelEvent(MESSAGE_DELETED, channelId, null, messageId, parentId, null, null);
	}

	public static ChatChannelEvent threadUpdated(String channelId, String messageId, int replyCount,
			String lastReplyAt) {
		return new ChatChannelEvent(THREAD_UPDATED, channelId, null, messageId, null, replyCount, lastReplyAt);
	}

}
