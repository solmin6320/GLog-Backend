package com.jandilog.notification.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.team.service.TeamMembershipEndedEvent;

// 탈퇴·추방·팀 삭제가 커밋되면 그 회원들의 그 팀 알림을 읽음으로 바꾼다 (S2-C08)
@Component
public class TeamLeftNotificationListener {

	private static final Logger log = LoggerFactory.getLogger(TeamLeftNotificationListener.class);

	private final NotificationService notificationService;

	public TeamLeftNotificationListener(NotificationService notificationService) {
		this.notificationService = notificationService;
	}

	// 알림 정리가 실패해도 소속 종료는 되돌리지 않는다. 기록만 한다
	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
	public void onMembershipEnded(TeamMembershipEndedEvent event) {
		try {
			notificationService.markTeamRead(event.teamId(), event.memberIds());
		} catch (RuntimeException e) {
			log.error("나간 팀의 알림을 읽음으로 바꾸지 못했어요. (teamId={})", event.teamId(), e);
		}
	}

}
