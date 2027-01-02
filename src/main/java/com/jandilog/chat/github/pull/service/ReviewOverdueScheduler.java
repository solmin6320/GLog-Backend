package com.jandilog.chat.github.pull.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 10분마다 오래된 리뷰 부탁을 알리고, 매일 04:50(KST) 오래 소식이 없는 PR을 지운다
@Component
public class ReviewOverdueScheduler {

	private static final Logger log = LoggerFactory.getLogger(ReviewOverdueScheduler.class);

	private final ReviewOverdueService service;

	public ReviewOverdueScheduler(ReviewOverdueService service) {
		this.service = service;
	}

	@Scheduled(cron = "${jandilog.github-news.overdue-cron:30 5/10 * * * *}", zone = "Asia/Seoul")
	public void notifyOverdue() {
		try {
			service.notifyOverdue();
		} catch (RuntimeException e) {
			log.error("오래된 리뷰 부탁을 알리지 못했어요. 다음 차례에 다시 해요.", e);
		}
	}

	@Scheduled(cron = "${jandilog.github-news.cleanup-cron:0 50 4 * * *}", zone = "Asia/Seoul")
	public void cleanup() {
		try {
			int deleted = service.deleteOld();
			if (deleted > 0) {
				log.info("오래 소식이 없는 PR을 지웠어요. ({}건)", deleted);
			}
		} catch (RuntimeException e) {
			log.error("오래된 PR 정리에 실패했어요. 다음 정리 때 다시 해요.", e);
		}
	}

}
