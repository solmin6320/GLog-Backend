package com.jandilog.notification.domain;

// 사이트 안 알림 종류 (DB명세서 3-4)
public enum NotificationType {

	CHANNEL_MESSAGE,
	MENTION,
	THREAD_REPLY,
	BOT,
	// 팀장이 됐어요: 직접 위임받았거나 팀장이 나가 자동으로 넘겨받음 (기능명세서 2장, 2026-12-14)
	TEAM_LEADER_ASSIGNED,
	// 나에게 PR 리뷰를 부탁함 (기능명세서 12장, 2027-01-02)
	REVIEW_REQUESTED,
	// 부탁받고 하루가 지나도 리뷰하지 않음. 한 번만
	REVIEW_OVERDUE

}
