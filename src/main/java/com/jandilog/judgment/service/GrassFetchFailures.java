package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.jandilog.judgment.domain.HoldReason;

// 회원별 최근 잔디 조회 실패. 화면 채움 쿨다운과 프로필 잔디 상태(아이디 변경)에 쓴다.
// Redis 키를 새로 두지 않고 서버 메모리에만 둔다. 재기동하면 비워진다 (2026-12-05 PM 결정 D-c).
// 실패한 GitHub 아이디와 함께 저장해, 회원이 다시 로그인해 아이디가 바뀌면 그 실패는 없는 것으로 본다
@Component
public class GrassFetchFailures {

	// 재시도 간격(Q-07)과 같다
	static final Duration COOLDOWN = Duration.ofMinutes(10);
	static final int MAX_ENTRIES = 10_000;

	record Failure(String githubLogin, HoldReason reason, Instant failedAt) {
	}

	private final ConcurrentHashMap<Long, Failure> failures = new ConcurrentHashMap<>();
	private final Clock clock;

	public GrassFetchFailures(Clock clock) {
		this.clock = clock;
	}

	public void recordFailure(long memberId, String githubLogin, HoldReason reason) {
		if (failures.size() >= MAX_ENTRIES && !failures.containsKey(memberId)) {
			evict();
		}
		failures.put(memberId, new Failure(githubLogin, reason, clock.instant()));
	}

	public void clear(long memberId) {
		failures.remove(memberId);
	}

	// 같은 아이디로 최근 10분 안에 실패했는가
	public boolean inCooldown(long memberId, String githubLogin) {
		return current(memberId, githubLogin)
				.filter(failure -> clock.instant().isBefore(failure.failedAt().plus(COOLDOWN)))
				.isPresent();
	}

	// 같은 아이디의 마지막 조회가 실패였다면 그 사유. 성공하면 지워진다
	public Optional<HoldReason> lastFailure(long memberId, String githubLogin) {
		return current(memberId, githubLogin).map(Failure::reason);
	}

	int size() {
		return failures.size();
	}

	private Optional<Failure> current(long memberId, String githubLogin) {
		return Optional.ofNullable(failures.get(memberId))
				.filter(failure -> Objects.equals(failure.githubLogin(), githubLogin));
	}

	// 상한에 닿으면 쿨다운이 끝난 API 오류부터 지우고, 그래도 차 있으면 쿨다운이 끝난 항목을 모두 지운다
	private void evict() {
		Instant expiredBefore = clock.instant().minus(COOLDOWN);
		failures.values().removeIf(f -> f.reason() == HoldReason.API_ERROR && f.failedAt().isBefore(expiredBefore));
		if (failures.size() >= MAX_ENTRIES) {
			failures.values().removeIf(f -> f.failedAt().isBefore(expiredBefore));
		}
	}

}
