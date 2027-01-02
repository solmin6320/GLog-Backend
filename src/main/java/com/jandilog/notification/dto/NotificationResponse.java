package com.jandilog.notification.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;

import com.jandilog.chat.domain.RepoNewsKind;
import com.jandilog.notification.domain.NotificationType;
import com.jandilog.post.dto.BoardAuthor;

// 알림 한 건. 지금 그 팀원이 아니면 accessible=false이고 팀·채널·메시지·보낸 사람·미리보기·주소를 비운다 (DB명세서 3-4).
// 웹소켓으로 나갈 때 GraphQL Notification과 같은 모양이다. actor는 웹소켓에서만 채우고, GraphQL은 actorId로 묶어 읽는다
public record NotificationResponse(
		String id,
		NotificationType type,
		boolean accessible,
		@JsonFormat(shape = JsonFormat.Shape.STRING) Long teamId,
		String teamName,
		@JsonFormat(shape = JsonFormat.Shape.STRING) Long channelId,
		String channelName,
		String messageId,
		String parentId,
		@JsonIgnore Long actorId,
		BoardAuthor actor,
		String preview,
		String url,
		RepoNewsKind newsKind,
		String createdAt,
		boolean read) {
}
