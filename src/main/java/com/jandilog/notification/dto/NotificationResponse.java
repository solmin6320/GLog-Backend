package com.jandilog.notification.dto;

import com.jandilog.notification.domain.NotificationType;

// 알림 한 건. 지금 그 팀원이 아니면 accessible=false이고 팀·채널·메시지·보낸 사람·미리보기를 비운다 (DB명세서 3-4)
public record NotificationResponse(String id, NotificationType type, boolean accessible, Long teamId,
		String teamName, Long channelId, String channelName, String messageId, String parentId, Long actorId, String preview,
		String createdAt, boolean read) {
}
