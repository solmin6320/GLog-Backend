package com.jandilog.judgment.service;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.jandilog.judgment.repository.JudgmentSourceRepository;

// 활성 회원의 프로필 잔디 전체 이력을 판정용 잔디 갱신과 같은 시각(새벽 6시)에 다시 불러온다.
// 한 회원이 실패해도 나머지는 이어서 하고, 실패한 회원의 프로필은 판정용 2주 캐시로 보인다
@Component
public class GrassHistoryScheduler {

	private static final Logger log = LoggerFactory.getLogger(GrassHistoryScheduler.class);

	private final JudgmentSourceRepository sourceRepository;
	private final GrassHistoryCacheService historyCacheService;

	public GrassHistoryScheduler(JudgmentSourceRepository sourceRepository,
			GrassHistoryCacheService historyCacheService) {
		this.sourceRepository = sourceRepository;
		this.historyCacheService = historyCacheService;
	}

	// failureReasons: 실패 사유 분포 (예: API_ERROR/429=2, IDENTITY_MISMATCH=1)
	public record Summary(int total, int refreshed, int failed, Map<String, Integer> failureReasons) {
	}

	@Scheduled(cron = "${jandilog.judgment.grass-refresh-cron:0 0 6 * * *}", zone = "Asia/Seoul")
	public void scheduledRefresh() {
		try {
			refreshAll();
		}
		catch (RuntimeException e) {
			log.error("잔디 전체 이력 갱신 작업이 실패했어요", e);
		}
	}

	public Summary refreshAll() {
		GrassBatchRefresh.Result result = GrassBatchRefresh.run(sourceRepository.findActiveMembers(),
				member -> historyCacheService.refresh(member.id(), member.githubId(), member.githubLogin()),
				"잔디 전체 이력", log);
		return new Summary(result.total(), result.refreshed(), result.failed(), result.failureReasons());
	}

}
