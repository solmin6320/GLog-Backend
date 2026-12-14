package com.jandilog.notification.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.chat.realtime.ChatRealtimePublisher;
import com.jandilog.notification.domain.Notification;
import com.jandilog.team.service.TeamLeaderAssignedEvent;

// 팀장 변경(직접 위임·관리자 위임·팀장 나가기 자동 넘김)이 커밋되면 새 팀장에게 '팀장이 됐어요' 알림을 만들고
// /user/queue/notifications 로 보낸다 (기능명세서 2장, 2026-12-14)
@Component
public class TeamLeaderNotificationListener {

	private static final Logger log = LoggerFactory.getLogger(TeamLeaderNotificationListener.class);

	private final NotificationService notificationService;
	private final ChatRealtimePublisher publisher;

	public TeamLeaderNotificationListener(NotificationService notificationService, ChatRealtimePublisher publisher) {
		this.notificationService = notificationService;
		this.publisher = publisher;
	}

	// 알림 저장·전송이 실패해도 팀장 변경은 되돌리지 않는다. 기록만 한다
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onLeaderAssigned(TeamLeaderAssignedEvent event) {
		try {
			notificationService.createTeamLeaderAssigned(event.teamId(), event.newLeaderId())
					.ifPresent(created -> push(event.newLeaderId(), created));
		} catch (RuntimeException e) {
			log.error("팀장 알림을 만들지 못했어요. (teamId={}, memberId={})", event.teamId(), event.newLeaderId(), e);
		}
	}

	private void push(long memberId, Notification created) {
		try {
			publisher.toUser(memberId, notificationService.toPush(created));
		} catch (RuntimeException e) {
			log.warn("알림을 실시간으로 보내지 못했어요. (memberId={})", memberId, e);
		}
	}

}
