package com.jandilog.notification.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.jandilog.chat.service.ChatMessageCreatedEvent;
import com.jandilog.notification.domain.NotificationType;

// 한 메시지의 알림 받는 사람과 종류를 정한다 (기능명세서 12장 구현 결정, DB명세서 3-4)
// 지금 팀원만 받고 보낸 사람은 받지 않는다. 한 사람에게 하나만: MENTION > THREAD_REPLY > CHANNEL_MESSAGE·BOT
public final class NotificationTargets {

	private NotificationTargets() {
	}

	// currentMembers: 지금 그 팀원(입력 순서대로 결과를 낸다), muted: 그 채널 알림을 끈 회원
	public static Map<Long, NotificationType> decide(ChatMessageCreatedEvent notice, Collection<Long> currentMembers,
			Set<Long> muted) {
		Map<Long, NotificationType> targets = new LinkedHashMap<>();
		for (Long memberId : currentMembers) {
			if (memberId.equals(notice.authorId())) {
				continue;
			}
			NotificationType type = typeFor(notice, memberId, muted.contains(memberId));
			if (type != null) {
				targets.put(memberId, type);
			}
		}
		return targets;
	}

	private static NotificationType typeFor(ChatMessageCreatedEvent notice, long memberId, boolean muted) {
		// 봇 문장은 GitHub 이슈 제목이 들어가므로 멘션으로 보지 않는다
		if (!notice.bot() && (notice.mentionAll() || notice.mentionIds().contains(memberId))) {
			return NotificationType.MENTION;
		}
		if (muted) {
			return null;
		}
		if (notice.parentId() != null) {
			// 답글은 채널 알림에 넣지 않고 스레드 참여자만 받는다
			return notice.threadParticipantIds().contains(memberId) ? NotificationType.THREAD_REPLY : null;
		}
		return notice.bot() ? NotificationType.BOT : NotificationType.CHANNEL_MESSAGE;
	}

}
