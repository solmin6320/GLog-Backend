package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.GrassRefreshResult;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

// 잔디 [새로고침] 버튼 (2026-12-12 사용자 결정, 잔디 최신화). 본인 판정용 구간을 바로 다시 받아 grass:를 덮어쓴다.
// Redis grassrefresh:{memberId}(값은 누른 시각, SET NX EX 600)로 10분에 한 번만. 누른 시도 자체로 막아 GitHub가 실패해도 간격은 남는다.
// 전체 이력 캐시가 있으면 그 구간 날짜만 바꾸고, 없으면 전체 이력도 한 번 채운다. 월요일 00:00~판정 시각 + 40분에는 거부한다.
// 자동 갱신과 같은 서버 전체 시간당 예산에서 한 번을 잡고, 바닥이면 간격 키를 잡지 않고 거부한다 (보안 검토 L3).
// 성공하면 GrassManuallyRefreshedEvent를 내 프로필 GitHub 정보도 뒤에서 다시 불러오게 한다 (2026-12-14 사용자 결정)
@Service
public class GrassManualRefreshService {

	private static final Logger log = LoggerFactory.getLogger(GrassManualRefreshService.class);
	private static final String KEY_PREFIX = "grassrefresh:";
	static final Duration INTERVAL = Duration.ofMinutes(10);
	// GRASS_REFRESH_TOO_SOON의 extensions.reason (프론트 요청 B1)
	static final String REASON_INTERVAL = "INTERVAL";
	static final String REASON_JUDGMENT_PROTECTION = "JUDGMENT_PROTECTION";
	static final String REASON_GLOBAL_QUOTA = "GLOBAL_QUOTA";

	private final StringRedisTemplate redis;
	private final MemberRepository memberRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassFetchFailures fetchFailures;
	private final GrassMondayFreeze mondayFreeze;
	private final GrassAutoRefreshService callBudget;
	private final Clock clock;
	private final ApplicationEventPublisher eventPublisher;

	public GrassManualRefreshService(StringRedisTemplate redis, MemberRepository memberRepository,
			GrassCacheService grassCacheService, GrassHistoryCacheService historyCacheService,
			GrassFetchFailures fetchFailures, GrassMondayFreeze mondayFreeze, GrassAutoRefreshService callBudget,
			Clock clock, ApplicationEventPublisher eventPublisher) {
		this.redis = redis;
		this.memberRepository = memberRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.fetchFailures = fetchFailures;
		this.mondayFreeze = mondayFreeze;
		this.callBudget = callBudget;
		this.clock = clock;
		this.eventPublisher = eventPublisher;
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	public GrassRefreshResult refreshMine(long memberId) {
		Member member = memberRepository.findById(memberId)
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
		rejectDuringMondayFreeze();
		reserveCall();
		Instant pressedAt = clock.instant();
		try {
			claimInterval(memberId, pressedAt);
		}
		catch (RuntimeException e) {
			callBudget.releaseCall();
			throw e;
		}
		// 검사 뒤 Redis 대기 중에 월요일 00:00을 넘겼을 수 있어 GitHub를 부르기 바로 앞에서 다시 본다 (보안 검토 L1)
		if (mondayFreeze.active()) {
			callBudget.releaseCall();
			releaseInterval(memberId);
			rejectDuringMondayFreeze();
		}

		GrassSnapshot snapshot;
		try {
			// 실패 사유는 refresh가 GrassFetchFailures에 남긴다(잔디 상태의 IDENTITY_MISMATCH 표시와 같은 기록)
			snapshot = grassCacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
		}
		catch (GrassFetchException e) {
			log.warn("잔디 새로고침 실패 memberId={} reason={}", memberId, e.failureKey());
			throw new ApiException(errorFor(e.getReason()));
		}
		catch (RuntimeException e) {
			fetchFailures.recordFailure(memberId, member.getGithubLogin(), HoldReason.API_ERROR);
			log.warn("잔디 새로고침 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
			throw new ApiException(ErrorCode.INTERNAL_ERROR);
		}
		refreshHistory(member, snapshot);
		publishRefreshed(memberId);
		return new GrassRefreshResult(KstFormats.of(snapshot.fetchedAt()), KstFormats.of(pressedAt.plus(INTERVAL)));
	}

	// 월요일 00:00~판정 시각 + 40분에는 간격 키를 잡지 않고 끝 시각까지 남은 초로 거부한다 (2026-12-12 PM 결정)
	private void rejectDuringMondayFreeze() {
		mondayFreeze.remaining().ifPresent(left -> {
			long seconds = Math.max(1, (left.toMillis() + 999) / 1000);
			throw tooSoon(seconds, REASON_JUDGMENT_PROTECTION);
		});
	}

	// 서버 전체 시간당 예산에서 한 번을 잡는다. 바닥이면 다음 시간 창까지 남은 초로 거부한다
	private void reserveCall() {
		if (!callBudget.reserveCall()) {
			throw tooSoon(callBudget.secondsUntilNextWindow(), REASON_GLOBAL_QUOTA);
		}
	}

	// 금지 구간에 걸려 부르지 않았으면 간격 키를 돌려준다. 실패해도 거부 응답은 그대로 낸다
	private void releaseInterval(long memberId) {
		try {
			redis.delete(key(memberId));
		}
		catch (DataAccessException e) {
			log.warn("잔디 새로고침 간격을 풀지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

	// 10분 간격 키를 잡는다. 이미 있으면 남은 초와 함께 거부하고, Redis를 못 쓰면 GitHub를 부르지 않고 거부한다
	private void claimInterval(long memberId, Instant pressedAt) {
		String key = key(memberId);
		Boolean claimed;
		try {
			claimed = redis.opsForValue().setIfAbsent(key, KstFormats.of(pressedAt), INTERVAL);
		}
		catch (DataAccessException e) {
			log.warn("잔디 새로고침 간격을 확인하지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			throw new ApiException(ErrorCode.INTERNAL_ERROR);
		}
		if (claimed == null) {
			throw new ApiException(ErrorCode.INTERNAL_ERROR);
		}
		if (!claimed) {
			throw tooSoon(retryAfterSeconds(memberId, key), REASON_INTERVAL);
		}
	}

	private static ApiException tooSoon(long retryAfterSeconds, String reason) {
		return new ApiException(ErrorCode.GRASS_REFRESH_TOO_SOON,
				Map.of("retryAfterSeconds", retryAfterSeconds, "reason", reason));
	}

	private long retryAfterSeconds(long memberId, String key) {
		Long ttl;
		try {
			ttl = redis.getExpire(key, TimeUnit.SECONDS);
		}
		catch (DataAccessException e) {
			log.warn("잔디 새로고침 간격을 확인하지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			throw new ApiException(ErrorCode.INTERNAL_ERROR);
		}
		if (ttl == null || ttl == -1) {
			return INTERVAL.toSeconds();
		}
		// 방금 만료됐으면(-2) 1초 뒤
		return Math.max(ttl, 1);
	}

	// 받는 쪽 실패는 새로고침 결과를 막지 않는다
	private void publishRefreshed(long memberId) {
		try {
			eventPublisher.publishEvent(new GrassManuallyRefreshedEvent(memberId));
		}
		catch (RuntimeException e) {
			log.warn("잔디 새로고침 뒤 GitHub 프로필 갱신을 맡기지 못했어요 memberId={} type={}", memberId,
					e.getClass().getSimpleName());
		}
	}

	// 전체 이력 실패는 2주 갱신 결과를 막지 않는다. Redis를 읽지 못하면 건드리지 않는다
	private void refreshHistory(Member member, GrassSnapshot snapshot) {
		long memberId = member.getId();
		try {
			GrassCacheState state = historyCacheService.state(memberId);
			if (state == GrassCacheState.PRESENT) {
				historyCacheService.mergeRecent(memberId, snapshot);
			}
			else if (state == GrassCacheState.ABSENT) {
				historyCacheService.refresh(memberId, member.getGithubId(), member.getGithubLogin());
			}
		}
		catch (GrassFetchException e) {
			log.warn("잔디 새로고침의 전체 이력 채우기 실패 memberId={} reason={}", memberId, e.failureKey());
		}
		catch (RuntimeException e) {
			log.warn("잔디 새로고침의 전체 이력 채우기 실패 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

	private static ErrorCode errorFor(HoldReason reason) {
		return reason == HoldReason.IDENTITY_MISMATCH ? ErrorCode.GRASS_IDENTITY_MISMATCH
				: ErrorCode.GRASS_FETCH_FAILED;
	}

}
