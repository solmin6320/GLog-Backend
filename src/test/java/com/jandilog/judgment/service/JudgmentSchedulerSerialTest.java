package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

// 스케줄러 풀이 2개 이상이어도 판정 쪽 세 작업(잔디 갱신·주간 판정·보류 재시도)은 겹치지 않고 차례로 돈다.
// 보류 재시도는 다른 작업이 돌고 있으면 건너뛴다
class JudgmentSchedulerSerialTest {

	private final WeeklyJudgmentBatchService batchService = mock(WeeklyJudgmentBatchService.class);
	private final JudgmentGapService gapService = mock(JudgmentGapService.class);
	private final JudgmentScheduler scheduler = new JudgmentScheduler(batchService, gapService);
	private final ExecutorService pool = Executors.newFixedThreadPool(2);

	@AfterEach
	void shutdown() {
		pool.shutdownNow();
	}

	@Test
	void 잔디_갱신이_도는_동안_주간_판정과_보류_재시도는_기다렸다가_돈다() throws Exception {
		CountDownLatch refreshing = new CountDownLatch(1);
		CountDownLatch finishRefresh = new CountDownLatch(1);
		when(batchService.refreshGrass()).then(invocation -> {
			refreshing.countDown();
			finishRefresh.await(10, TimeUnit.SECONDS);
			return null;
		});

		Future<?> refresh = pool.submit(scheduler::refreshGrass);
		assertThat(refreshing.await(10, TimeUnit.SECONDS)).isTrue();
		Future<?> judge = pool.submit(() -> {
			scheduler.judgeLastWeek();
			scheduler.retryHolds();
		});

		// 갱신이 끝나기 전에는 판정도 재시도도 시작하지 않는다
		Thread.sleep(300);
		verify(batchService, never()).judgeLastWeek();
		verify(batchService, never()).retryHolds();
		assertThat(judge.isDone()).isFalse();

		finishRefresh.countDown();
		refresh.get(10, TimeUnit.SECONDS);
		judge.get(10, TimeUnit.SECONDS);
		verify(batchService, timeout(1000)).judgeLastWeek();
		verify(batchService, timeout(1000)).retryHolds();
	}

	@Test
	void 다른_작업이_도는_동안_보류_재시도는_기다리지_않고_건너뛴다() throws Exception {
		CountDownLatch refreshing = new CountDownLatch(1);
		CountDownLatch finishRefresh = new CountDownLatch(1);
		when(batchService.refreshGrass()).then(invocation -> {
			refreshing.countDown();
			finishRefresh.await(10, TimeUnit.SECONDS);
			return null;
		});

		Future<?> refresh = pool.submit(scheduler::refreshGrass);
		assertThat(refreshing.await(10, TimeUnit.SECONDS)).isTrue();
		// 두 번째 스레드는 잠금을 기다리지 않고 바로 돌아온다
		pool.submit(scheduler::retryHolds).get(2, TimeUnit.SECONDS);
		verify(batchService, never()).retryHolds();

		finishRefresh.countDown();
		refresh.get(10, TimeUnit.SECONDS);
		// 다음 실행(10분 뒤)에는 잠금이 비어 있어 돈다
		pool.submit(scheduler::retryHolds).get(10, TimeUnit.SECONDS);
		verify(batchService).retryHolds();
	}

	@Test
	void 보류_재시도가_예외로_끝나도_잠금을_풀어_다음_작업이_돈다() throws Exception {
		when(batchService.retryHolds()).thenThrow(new IllegalStateException("시험용 실패"));

		pool.submit(scheduler::retryHolds).get(10, TimeUnit.SECONDS);
		pool.submit(scheduler::judgeLastWeek).get(10, TimeUnit.SECONDS);

		verify(batchService).judgeLastWeek();
	}

	@Test
	void 주간_판정은_판정_뒤에_빈_판정을_채우고_한도_밖_빈_주를_기록한_뒤_한도를_넘은_보류를_정리한다() {
		scheduler.judgeLastWeek();

		InOrder order = inOrder(batchService, gapService);
		order.verify(batchService).judgeLastWeek();
		order.verify(gapService).fillGaps();
		order.verify(gapService).recordExpiredGaps();
		order.verify(gapService).settleExpiredHolds();
	}

	@Test
	void 보류_재시도는_한도를_넘은_보류를_먼저_확정한_뒤_나머지를_다시_돈다() {
		scheduler.retryHolds();

		InOrder order = inOrder(batchService, gapService);
		order.verify(gapService).settleExpiredHolds();
		order.verify(batchService).retryHolds();
	}

	@Test
	void 한_작업이_예외로_끝나도_잠금을_풀어_다음_작업이_돈다() throws Exception {
		when(batchService.refreshGrass()).thenThrow(new IllegalStateException("시험용 실패"));

		pool.submit(scheduler::refreshGrass).get(10, TimeUnit.SECONDS);
		pool.submit(scheduler::judgeLastWeek).get(10, TimeUnit.SECONDS);

		verify(batchService).judgeLastWeek();
	}

}
