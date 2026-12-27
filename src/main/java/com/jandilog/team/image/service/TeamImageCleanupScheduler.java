package com.jandilog.team.image.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 매일 04:40(KST) 팀 이미지 정리. 채팅 첨부 정리(04:30) 뒤, 06:00 잔디 갱신 앞이다
@Component
public class TeamImageCleanupScheduler {

	private static final Logger log = LoggerFactory.getLogger(TeamImageCleanupScheduler.class);

	private final TeamImagePurger purger;

	public TeamImageCleanupScheduler(TeamImagePurger purger) {
		this.purger = purger;
	}

	@Scheduled(cron = "${jandilog.team-image.cleanup-cron:0 40 4 * * *}", zone = "Asia/Seoul")
	public void cleanup() {
		try {
			purger.cleanup();
		}
		catch (RuntimeException e) {
			log.error("팀 이미지 정리에 실패했어요. 다음 정리 때 다시 해요.", e);
		}
	}

}
