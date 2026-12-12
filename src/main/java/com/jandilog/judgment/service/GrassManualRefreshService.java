package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
// 전체 이력 캐시가 있으면 그 구간 날짜만 바꾸고, 없으면 전체 이력도 한 번 채운다. 월요일 00:00~정기 판정 시각에는 거부한다
@Service
public class GrassManualRefreshService {

	private static final Logger log = LoggerFactory.getLogger(GrassManualRefreshService.class);
	private static final String KEY_PREFIX = "grassrefresh:";
	static final Duration INTERVAL = Duration.ofMinutes(10);

	private final StringRedisTemplate redis;
	private final MemberRepository memberRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassFetchFailures fetchFailures;
	private final GrassMondayFreeze mondayFreeze;
	private final Clock clock;

	public GrassManualRefreshService(StringRedisTemplate redis, MemberRepository memberRepository,
			GrassCacheService grassCacheService, GrassHistoryCacheService historyCacheService,
			GrassFetchFailures fetchFailures, GrassMondayFreeze mondayFreeze, Clock clock) {
		this.redis = redis;
		this.memberRepository = memberRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.fetchFailures = fetchFailures;
		this.mondayFreeze = mondayFreeze;
		this.clock = clock;
	}

	public static String key(long memberId) {
		return KEY_PREFIX + memberId;
	}

	public GrassRefreshResult refreshMine(long memberId) {
		Member member = memberRepository.findById(memberId)
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
		rejectDuringMondayFreeze();
		Instant pressedAt = clock.instant();
		claimInterval(memberId, pressedAt);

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
		return new GrassRefreshResult(KstFormats.of(snapshot.fetchedAt()), KstFormats.of(pressedAt.plus(INTERVAL)));
	}

	// 월요일 00:00~정기 판정 시각에는 간격 키를 잡지 않고 판정 시각까지 남은 초로 거부한다 (2026-12-12 PM 결정)
	private void rejectDuringMondayFreeze() {
		mondayFreeze.remaining().ifPresent(left -> {
			long seconds = Math.max(1, (left.toMillis() + 999) / 1000);
			throw new ApiException(ErrorCode.GRASS_REFRESH_TOO_SOON, Map.of("retryAfterSeconds", seconds));
		});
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
			throw new ApiException(ErrorCode.GRASS_REFRESH_TOO_SOON,
					Map.of("retryAfterSeconds", retryAfterSeconds(memberId, key)));
		}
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
