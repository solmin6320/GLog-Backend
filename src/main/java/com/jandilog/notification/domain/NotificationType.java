package com.jandilog.notification.domain;

// 사이트 안 알림 종류 (DB명세서 3-4)
public enum NotificationType {

	CHANNEL_MESSAGE,
	MENTION,
	THREAD_REPLY,
	BOT,
	// 팀장이 됐어요: 직접 위임받았거나 팀장이 나가 자동으로 넘겨받음 (기능명세서 2장, 2026-12-14)
	TEAM_LEADER_ASSIGNED

}
