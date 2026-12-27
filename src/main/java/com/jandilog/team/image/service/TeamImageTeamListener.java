package com.jandilog.team.image.service;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jandilog.team.service.TeamDeletedEvent;

// 팀 삭제가 커밋되면 그 팀의 이미지 파일을 뒤에서 지운다. 주소는 팀 삭제 트랜잭션이 이미 끊었다
@Component
public class TeamImageTeamListener {

	private final TeamImagePurger purger;

	public TeamImageTeamListener(TeamImagePurger purger) {
		this.purger = purger;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onTeamDeleted(TeamDeletedEvent event) {
		purger.deleteTeamLater(event.teamId());
	}

}
