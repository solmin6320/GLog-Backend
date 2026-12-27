package com.jandilog.common.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.testsupport.auth.MutableClock;

// 짧은 저장: 시간 경과 전후, 동시 요청은 한 번만 읽기, 실패는 저장 안 함, 항목 수 상한 (2026-12-26 사용자 결정)
class TimedCacheTest {

	private static final Instant START = Instant.parse("2026-12-26T01:00:00Z");
	private static final Duration TTL = Duration.ofSeconds(60);

	private final MutableClock clock = new MutableClock();
	private final AtomicInteger loads = new AtomicInteger();
	private TimedCache<String, Integer> cache;

	@BeforeEach
	void setUp() {
		clock.fixAt(START);
		cache = new TimedCache<>(TTL, 3, clock);
	}

	private int read(String key) {
		return cache.get(key, loads::incrementAndGet);
	}

	@Test
	void 저장_시간_안에는_다시_읽지_않고_지나면_다시_읽는다() {
		assertThat(read("a")).isEqualTo(1);
		clock.fixAt(START.plus(TTL).minusMillis(1));
		assertThat(read("a")).isEqualTo(1);

		clock.fixAt(START.plus(TTL));
		assertThat(read("a")).isEqualTo(2);
		// 다시 읽은 때부터 새로 센다
		clock.fixAt(START.plus(TTL).plusSeconds(59));
		assertThat(read("a")).isEqualTo(2);
	}

	@Test
	void 키마다_따로_저장하고_null_키도_받는다() {
		assertThat(read("a")).isEqualTo(1);
		assertThat(read(null)).isEqualTo(2);
		assertThat(read("a")).isEqualTo(1);
		assertThat(read(null)).isEqualTo(2);
	}

	@Test
	void 저장_시간이_0이면_매번_읽는다() {
		TimedCache<String, Integer> off = new TimedCache<>(Duration.ZERO, 3, clock);

		assertThat(off.get("a", loads::incrementAndGet)).isEqualTo(1);
		assertThat(off.get("a", loads::incrementAndGet)).isEqualTo(2);
		assertThat(off.size()).isZero();
	}

	@Test
	void 읽기에_실패하면_저장하지_않고_다음에_다시_읽는다() {
		assertThatThrownBy(() -> cache.get("a", () -> {
			throw new IllegalStateException("down");
		})).isInstanceOf(IllegalStateException.class).hasMessage("down");
		assertThat(cache.size()).isZero();

		assertThat(read("a")).isEqualTo(1);
	}

	@Test
	void 상한을_넘으면_먼저_읽은_키부터_버린다() {
		read("a");
		read("b");
		read("c");
		read("d");

		assertThat(cache.size()).isEqualTo(3);
		assertThat(read("b")).isEqualTo(2);
		assertThat(read("a")).isEqualTo(5);
	}

	@Test
	void 같은_키를_동시에_물으면_한_번만_읽는다() throws Exception {
		CountDownLatch loading = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		List<Thread> waiters = new ArrayList<>();
		ExecutorService pool = Executors.newFixedThreadPool(9);
		try {
			Future<Integer> first = pool.submit(() -> cache.get("a", () -> {
				loading.countDown();
				awaitQuietly(release);
				return loads.incrementAndGet();
			}));
			assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
			List<Future<Integer>> others = submitWaiters(pool, waiters);

			release.countDown();

			assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(1);
			for (Future<Integer> other : others) {
				assertThat(other.get(5, TimeUnit.SECONDS)).isEqualTo(1);
			}
			assertThat(loads).hasValue(1);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void 함께_기다리던_읽기가_실패하면_같은_오류로_끝나고_저장하지_않는다() throws Exception {
		CountDownLatch loading = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		List<Thread> waiters = new ArrayList<>();
		ExecutorService pool = Executors.newFixedThreadPool(9);
		try {
			Future<Integer> first = pool.submit(() -> cache.get("a", () -> {
				loading.countDown();
				awaitQuietly(release);
				throw new IllegalStateException("down");
			}));
			assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue();
			List<Future<Integer>> others = submitWaiters(pool, waiters);

			release.countDown();

			others.add(first);
			for (Future<Integer> each : others) {
				assertThatThrownBy(() -> each.get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
						.cause().isInstanceOf(IllegalStateException.class).hasMessage("down");
			}
			assertThat(loads).hasValue(0);
			assertThat(read("a")).isEqualTo(1);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	// 같은 키를 묻는 스레드 8개가 모두 결과를 기다리는 상태가 될 때까지 기다린다
	private List<Future<Integer>> submitWaiters(ExecutorService pool, List<Thread> waiters) throws Exception {
		List<Future<Integer>> futures = new ArrayList<>();
		CountDownLatch started = new CountDownLatch(8);
		for (int i = 0; i < 8; i++) {
			futures.add(pool.submit(() -> {
				synchronized (waiters) {
					waiters.add(Thread.currentThread());
				}
				started.countDown();
				return read("a");
			}));
		}
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (!waiters.stream().allMatch(thread -> thread.getState() == Thread.State.WAITING)) {
			assertThat(System.nanoTime()).as("대기 상태가 되지 않음").isLessThan(deadline);
			Thread.sleep(5);
		}
		return futures;
	}

	private static void awaitQuietly(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

}
