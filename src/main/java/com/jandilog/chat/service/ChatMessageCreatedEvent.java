package com.jandilog.chat.service;

import java.util.Set;

import com.jandilog.chat.domain.RepoNewsKind;

// 채팅 메시지 저장 뒤 발행하는 Spring 이벤트 (알림 생성용, 기능명세서 12장).
// 트랜잭션 밖에서 발행한다. messageId·parentId는 Mongo _id 16진수, authorId는 봇이면 null.
// preview는 앞 100자(코드포인트). mentionIds는 지금 팀원 중 본문에서 부른 사람(보낸 사람 제외),
// threadParticipantIds는 답글일 때만 원래 작성자 + 그 스레드 답글 작성자(보낸 사람 제외, 지금 팀원만), 아니면 빈 집합.
// newsKind는 봇이 올린 GitHub 소식의 종류, 봇이 아니면 null
public record ChatMessageCreatedEvent(
		long teamId,
		long channelId,
		String messageId,
		String parentId,
		Long authorId,
		boolean bot,
		String preview,
		Set<Long> mentionIds,
		boolean mentionAll,
		Set<Long> threadParticipantIds,
		RepoNewsKind newsKind) {

	public ChatMessageCreatedEvent {
		mentionIds = Set.copyOf(mentionIds);
		threadParticipantIds = Set.copyOf(threadParticipantIds);
	}

}
