package com.jandilog.notification.service;

import java.util.Set;

// 알림을 만들 채팅 메시지 정보. messageId·parentId는 chat_messages의 _id(16진수), authorId는 봇이면 null
// threadParticipantIds는 답글일 때만: 원래 작성자 + 그 스레드 답글 작성자
public record ChatMessageNotice(long teamId, long channelId, String messageId, String parentId, Long authorId,
		boolean bot, String preview, Set<Long> mentionIds, boolean mentionAll, Set<Long> threadParticipantIds) {

	public ChatMessageNotice {
		mentionIds = mentionIds == null ? Set.of() : Set.copyOf(mentionIds);
		threadParticipantIds = threadParticipantIds == null ? Set.of() : Set.copyOf(threadParticipantIds);
	}

	public boolean reply() {
		return parentId != null;
	}

}
