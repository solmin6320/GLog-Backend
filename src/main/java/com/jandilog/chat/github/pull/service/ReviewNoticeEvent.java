package com.jandilog.chat.github.pull.service;

import java.util.List;

import com.jandilog.notification.domain.NotificationType;

// 리뷰 알림을 만들거나(type) 끝난 알림을 읽음으로 바꾸라고 알린다(type이 null).
// githubIds는 받는 사람의 GitHub id, label은 알림에 보일 'GLog PR #12 '제목''
public record ReviewNoticeEvent(NotificationType type, long teamId, long pullRequestId, String label, String url,
		List<Long> githubIds) {
}
