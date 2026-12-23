package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

// 어느 화면에서 온 요청이든 본인 잔디 캐시를 확인해 오래됐으면 자동 갱신에 맡긴다 (2026-12-23 사용자 결정).
// Redis는 전용 스레드 하나가 읽어 요청을 늦추지 않는다. 회원마다 5초에 한 번만 확인하고 KST 날짜가 바뀌면 바로 확인한다.
// 캐시가 없으면 아무것도 하지 않는다(로그인·화면 채움이 맡는다)
@Service
public class GrassRequestRefreshService {

	private static final Logger log = LoggerFactory.getLogger(GrassRequestRefreshService.class);

	// 2분 기준의 여유(PING_SLACK 20초)보다 짧아야 2분마다 오는 요청이 이 간격에 걸려 한 번 건너뛰지 않는다
	static final Duration CHECK_INTERVAL = Duration.ofSeconds(5);
	// 확인 시각 기록 상한. 넘으면 가장 오래전에 확인한 회원부터 지운다
	static final int MAX_CHECK_ENTRIES = 10_000;
	static final int QUEUE_CAPACITY = 200;

	private final GrassCacheService grassCacheService;
	private final GrassAutoRefreshService autoRefreshService;
	private final Clock clock;
	private final ExecutorService executor;
	private final Map<Long, Instant> checkedAt = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Long, Instant> eldest) {
			return size() > MAX_CHECK_ENTRIES;
		}
	};

	@Autowired
	public GrassRequestRefreshService(GrassCacheService grassCacheService, GrassAutoRefreshService autoRefreshService,
			Clock clock) {
		this(grassCacheService, autoRefreshService, clock, newExecutor());
	}

	GrassRequestRefreshService(GrassCacheService grassCacheService, GrassAutoRefreshService autoRefreshService,
			Clock clock, ExecutorService executor) {
		this.grassCacheService = grassCacheService;
		this.autoRefreshService = autoRefreshService;
		this.clock = clock;
		this.executor = executor;
	}

	private static ExecutorService newExecutor() {
		return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
				runnable -> {
					Thread thread = new Thread(runnable, "grass-request-check");
					thread.setDaemon(true);
					return thread;
				}, new ThreadPoolExecutor.AbortPolicy());
	}

	// 확인을 맡기고 바로 돌아온다. 대기열이 차면 버리고 다음 요청이 다시 맡긴다
	public void onRequest(long memberId) {
		if (!claimCheck(memberId)) {
			return;
		}
		try {
			executor.execute(() -> check(memberId));
		}
		catch (RejectedExecutionException e) {
			synchronized (checkedAt) {
				checkedAt.remove(memberId);
			}
		}
	}

	private boolean claimCheck(long memberId) {
		Instant now = clock.instant();
		synchronized (checkedAt) {
			Instant last = checkedAt.get(memberId);
			// 서버 시계가 뒤로 갔으면(last가 미래) 막지 않는다
			if (last != null && !now.isBefore(last) && now.isBefore(last.plus(CHECK_INTERVAL))
					&& kstDate(last).equals(kstDate(now))) {
				return false;
			}
			checkedAt.put(memberId, now);
			return true;
		}
	}

	private static LocalDate kstDate(Instant instant) {
		return LocalDate.ofInstant(instant, KST);
	}

	private void check(long memberId) {
		try {
			autoRefreshService.offerOwnOnRequest(memberId, grassCacheService.findLatest(memberId));
		}
		catch (RuntimeException e) {
			log.warn("요청 때 잔디 확인을 건너뛰었어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
		}
	}

	int checkEntries() {
		synchronized (checkedAt) {
			return checkedAt.size();
		}
	}

	@PreDestroy
	public void stop() {
		executor.shutdownNow();
	}

}
