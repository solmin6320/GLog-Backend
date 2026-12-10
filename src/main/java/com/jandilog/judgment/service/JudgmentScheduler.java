package com.jandilog.judgment.service;

import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 판정 관련 정기 작업 (기능명세서 5장). 시각은 모두 Asia/Seoul이며 기본값은 구현 기본값이다:
// 매일 06:00 잔디 캐시 갱신, 월요일 07:00 직전 주 판정(갱신 이후), 10분마다 보류 자동 재시도(상한 3회).
// 주간 판정 뒤에는 조회 한도 안의 빈 판정을 채우고(Q-16) 한도 밖 빈 주를 기록하며(Q-S04),
// 판정과 재시도 때마다 한도를 넘은 보류를 확정한다(Q-15·Q-S02).
// 스케줄러 풀이 2개 이상이어도 이 세 작업은 한 잠금으로 차례로 돌아 갱신과 판정이 겹치지 않는다.
// 보류 재시도는 다른 작업이 돌고 있으면 기다리지 않고 건너뛴다(10분 뒤 다시 돈다). 기다리는 재시도가 두 번째 스레드를 쥐어
// 전체 이력 갱신이 밀리지 않게 한다. 같은 작업은 앞 실행이 끝나야 다음 실행을 잡으므로 겹쳐 돌지 않는다
@Component
@ConditionalOnProperty(name = "jandilog.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class JudgmentScheduler {

	private static final Logger log = LoggerFactory.getLogger(JudgmentScheduler.class);

	private final WeeklyJudgmentBatchService batchService;
	private final JudgmentGapService gapService;
	private final ReentrantLock taskLock = new ReentrantLock();

	public JudgmentScheduler(WeeklyJudgmentBatchService batchService, JudgmentGapService gapService) {
		this.batchService = batchService;
		this.gapService = gapService;
	}

	@Scheduled(cron = "${jandilog.judgment.grass-refresh-cron:0 0 6 * * *}", zone = "Asia/Seoul")
	public void refreshGrass() {
		run("잔디 갱신", batchService::refreshGrass);
	}

	@Scheduled(cron = "${jandilog.judgment.weekly-cron:0 0 7 * * MON}", zone = "Asia/Seoul")
	public void judgeLastWeek() {
		run("주간 판정", () -> {
			batchService.judgeLastWeek();
			gapService.fillGaps();
			gapService.recordExpiredGaps();
			gapService.settleExpiredHolds();
		});
	}

	@Scheduled(cron = "${jandilog.judgment.retry-cron:0 */10 * * * *}", zone = "Asia/Seoul")
	public void retryHolds() {
		if (!taskLock.tryLock()) {
			log.info("다른 판정 작업이 돌고 있어 이번 보류 재시도는 건너뛰어요");
			return;
		}
		runLocked("보류 재시도", () -> {
			gapService.settleExpiredHolds();
			batchService.retryHolds();
		});
	}

	// 한 작업이 예외로 끝나도 다음 실행은 이어진다. 앞 작업이 돌고 있으면 끝날 때까지 기다린다
	private void run(String name, Runnable task) {
		taskLock.lock();
		runLocked(name, task);
	}

	// 잠금을 쥔 상태에서 불러 작업을 돌리고 잠금을 푼다
	private void runLocked(String name, Runnable task) {
		try {
			task.run();
		}
		catch (RuntimeException e) {
			log.error("{} 작업이 실패했어요", name, e);
		}
		finally {
			taskLock.unlock();
		}
	}

}
