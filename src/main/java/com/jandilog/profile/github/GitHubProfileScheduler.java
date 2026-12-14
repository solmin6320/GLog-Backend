package com.jandilog.profile.github;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassBatchRefresh;

// 활성 회원의 프로필 GitHub 공개 정보를 잔디 갱신과 같은 시각(새벽 6시)에 다시 불러온다.
// 한 회원이 실패해도 나머지는 이어서 하고, 실패한 회원은 이전 캐시를 그대로 둔다(TTL 26시간)
@Component
public class GitHubProfileScheduler {

	private static final Logger log = LoggerFactory.getLogger(GitHubProfileScheduler.class);

	private final JudgmentSourceRepository sourceRepository;
	private final GitHubProfileCacheService cacheService;

	public GitHubProfileScheduler(JudgmentSourceRepository sourceRepository, GitHubProfileCacheService cacheService) {
		this.sourceRepository = sourceRepository;
		this.cacheService = cacheService;
	}

	public record Summary(int total, int refreshed, int failed, Map<String, Integer> failureReasons) {
	}

	@Scheduled(cron = "${jandilog.judgment.grass-refresh-cron:0 0 6 * * *}", zone = "Asia/Seoul")
	public void scheduledRefresh() {
		try {
			refreshAll();
		}
		catch (RuntimeException e) {
			log.error("GitHub 프로필 정보 갱신 작업이 실패했어요", e);
		}
	}

	// findActiveMembers는 ACTIVE 회원만 준다
	public Summary refreshAll() {
		GrassBatchRefresh.Result result = GrassBatchRefresh.run(sourceRepository.findActiveMembers(),
				member -> cacheService.refresh(member.id(), member.githubId(), member.githubLogin()),
				"GitHub 프로필", log);
		return new Summary(result.total(), result.refreshed(), result.failed(), result.failureReasons());
	}

}
