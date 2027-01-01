package com.jandilog.profile.github;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.GrassMondayFreeze;

// 활성 회원의 레포 정보를 하루 한 번 다시 받는다. 별 · 릴리스 · 배포는 푸시 없이도 바뀌어 모든 레포를 받는다.
// 실패한 회원은 이전 캐시를 그대로 둔다(TTL 26시간)
@Service
public class RepositoryInfoRefreshService {

	private static final Logger log = LoggerFactory.getLogger(RepositoryInfoRefreshService.class);

	private final JudgmentSourceRepository sourceRepository;
	private final RepositoryInfoCacheService cache;
	private final RepositoryInfoClient client;
	private final GrassMondayFreeze mondayFreeze;

	public RepositoryInfoRefreshService(JudgmentSourceRepository sourceRepository, RepositoryInfoCacheService cache,
			RepositoryInfoClient client, GrassMondayFreeze mondayFreeze) {
		this.sourceRepository = sourceRepository;
		this.cache = cache;
		this.client = client;
		this.mondayFreeze = mondayFreeze;
	}

	public record Summary(int total, int refreshed, int failed) {
	}

	public Summary refreshAll() {
		var members = sourceRepository.findActiveMembers();
		int refreshed = 0;
		int failed = 0;
		for (MemberRef member : members) {
			// GraphQL 한도는 판정과 함께 쓴다
			if (Thread.currentThread().isInterrupted() || mondayFreeze.active()) {
				break;
			}
			try {
				cache.replaceAll(member.id(), client.fetch(member.githubId(), member.githubLogin()));
				refreshed++;
			}
			catch (RepositoryFetchException e) {
				failed++;
				log.warn("레포 정보 조회 실패 memberId={} reason={}", member.id(), e.getMessage());
				if (e.getKind() == RepositoryFetchException.Kind.STOP) {
					break;
				}
				if (e.getKind() == RepositoryFetchException.Kind.GONE) {
					deleteQuietly(member.id());
				}
			}
			catch (RuntimeException e) {
				failed++;
				log.warn("레포 정보 갱신 실패 memberId={} type={}", member.id(), e.getClass().getSimpleName());
			}
		}
		log.info("레포 정보 갱신 완료 total={} refreshed={} failed={}", members.size(), refreshed, failed);
		return new Summary(members.size(), refreshed, failed);
	}

	private void deleteQuietly(long memberId) {
		try {
			cache.delete(memberId);
		}
		catch (RuntimeException e) {
			log.warn("레포 정보 캐시를 지우지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

}
