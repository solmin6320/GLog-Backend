package com.jandilog.judgment.service;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;

// 기동 보충: 오늘 잔디 캐시가 없는 활성 회원만 판정용 2주 캐시와 프로필 전체 이력 캐시를 채운다.
// 새벽 6시 갱신처럼 회원별 실패는 로그만 남기고 나머지는 계속한다. 캐시가 있으면 부르지 않아 하루 1회를 지킨다(기능명세서 5장).
// Redis를 읽지 못한 회원은 건너뛴다(저장도 못 해 GitHub만 부르게 된다)
@Service
public class GrassStartupRefillService {

	private static final Logger log = LoggerFactory.getLogger(GrassStartupRefillService.class);

	// grass·history: 키별로 채운 수, failed: 실패 수, skipped: 이미 있거나 Redis를 읽지 못해 건너뛴 수
	public record Summary(int total, int grassFilled, int historyFilled, int failed, int skipped, boolean stopped,
			Map<String, Integer> failureReasons) {
	}

	private final JudgmentSourceRepository sourceRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;

	public GrassStartupRefillService(JudgmentSourceRepository sourceRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService) {
		this.sourceRepository = sourceRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
	}

	// stopRequested: 종료 신호. 회원마다 확인해 멈춘다
	public Summary refillMissing(BooleanSupplier stopRequested) {
		List<MemberRef> members = sourceRepository.findActiveMembers();
		int grassFilled = 0;
		int historyFilled = 0;
		int failed = 0;
		int skipped = 0;
		boolean stopped = false;
		GrassFailureTally tally = new GrassFailureTally();
		for (MemberRef member : members) {
			if (stopRequested.getAsBoolean()) {
				stopped = true;
				break;
			}
			if (grassCacheService.todayState(member.id()) == GrassCacheState.ABSENT) {
				if (fill(member, tally, () -> grassCacheService.getOrFetch(member.id(), member.githubId(),
						member.githubLogin()))) {
					grassFilled++;
				}
				else {
					failed++;
				}
			}
			else {
				skipped++;
			}
			if (stopRequested.getAsBoolean()) {
				stopped = true;
				break;
			}
			if (historyCacheService.state(member.id()) == GrassCacheState.ABSENT) {
				if (fill(member, tally,
						() -> historyCacheService.refresh(member.id(), member.githubId(), member.githubLogin()))) {
					historyFilled++;
				}
				else {
					failed++;
				}
			}
			else {
				skipped++;
			}
		}
		log.info("기동 잔디 보충 완료 total={} grassFilled={} historyFilled={} failed={} skipped={} stopped={}",
				members.size(), grassFilled, historyFilled, failed, skipped, stopped);
		if (!tally.isEmpty()) {
			log.warn("기동 잔디 보충 실패 사유 분포 {}", tally);
		}
		return new Summary(members.size(), grassFilled, historyFilled, failed, skipped, stopped, tally.counts());
	}

	private static boolean fill(MemberRef member, GrassFailureTally tally, Runnable call) {
		try {
			call.run();
			return true;
		}
		catch (GrassFetchException e) {
			tally.add(e);
			log.warn("기동 잔디 보충 실패 memberId={} reason={}", member.id(), e.failureKey());
		}
		catch (RuntimeException e) {
			tally.addUnexpected(e);
			log.warn("기동 잔디 보충 실패 memberId={} type={}", member.id(), e.getClass().getSimpleName());
		}
		return false;
	}

}
