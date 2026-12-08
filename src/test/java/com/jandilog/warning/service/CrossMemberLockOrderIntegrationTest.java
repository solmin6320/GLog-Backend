package com.jandilog.warning.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.exemption.dto.ExemptionPeriodInput;
import com.jandilog.exemption.service.ExemptionPeriodService;
import com.jandilog.testsupport.warning.WarningIntegrationTest;

// PR #89 보안 검토 후속: 한 회원 행을 잠근 뒤 다른 회원을 FK로 참조하는 쓰기가 서로 엇갈려도 교착하지 않는다.
// 대상·행위자 회원 행을 FK 쓰기 전에 id 오름차순으로 함께 잠그는지 본다
class CrossMemberLockOrderIntegrationTest extends WarningIntegrationTest {

	private static final int ROUNDS = 6;

	@Autowired
	private PenaltyFulfillmentService fulfillmentService;
	@Autowired
	private ExemptionPeriodService periodService;

	private final ExecutorService pool = Executors.newFixedThreadPool(2);
	private final List<Long> admins = new ArrayList<>();

	@AfterEach
	void tearDownPool() {
		pool.shutdownNow();
		for (long admin : admins) {
			jdbc.update("delete from exemption_period where created_by = ?", admin);
		}
	}

	@Test
	void 두_관리자가_서로의_벌칙_이행을_동시에_기록해도_교착_없이_둘_다_반영된다() throws Exception {
		for (int round = 0; round < ROUNDS; round++) {
			long a = fixture.admin();
			long b = fixture.admin();
			fixture.history(a, "FFF");
			fixture.history(b, "FFF");

			runTogether(() -> fulfillmentService.fulfill(a, b), () -> fulfillmentService.fulfill(b, a));

			assertThat(fixture.count("select count(*) from penalty_fulfillment where member_id = ? and admin_id = ?", b, a))
					.as("%d회차 a→b", round).isEqualTo(1);
			assertThat(fixture.count("select count(*) from penalty_fulfillment where member_id = ? and admin_id = ?", a, b))
					.as("%d회차 b→a", round).isEqualTo(1);
		}
	}

	@Test
	void 두_관리자가_다른_주를_면제_기간으로_동시에_등록해도_교착_없이_둘_다_등록된다() throws Exception {
		for (int round = 0; round < ROUNDS; round++) {
			long a = fixture.admin();
			long b = fixture.admin();
			admins.add(a);
			admins.add(b);
			LocalDate weekA = freeMonday();
			LocalDate weekB = weekA.plusWeeks(1);

			runTogether(() -> periodService.create(a, new ExemptionPeriodInput(weekA.toString(), "동시 등록 A")),
					() -> periodService.create(b, new ExemptionPeriodInput(weekB.toString(), "동시 등록 B")));

			assertThat(fixture.count("select count(*) from exemption_period where created_by in (?, ?)", a, b))
					.as("%d회차", round).isEqualTo(2);
		}
	}

	// 두 작업을 같은 순간에 시작해 둘 다 예외 없이 끝나는지 본다. 교착이면 한쪽이 PostgreSQL 교착 오류로 끝난다
	private void runTogether(Callable<?> first, Callable<?> second) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		Future<?> one = pool.submit(() -> {
			start.await();
			return first.call();
		});
		Future<?> two = pool.submit(() -> {
			start.await();
			return second.call();
		});
		start.countDown();
		one.get(30, TimeUnit.SECONDS);
		two.get(30, TimeUnit.SECONDS);
	}

	// 다른 테스트와 겹치지 않는 먼 미래의 빈 월요일 (이어지는 다음 주도 비어 있어야 한다)
	private LocalDate freeMonday() {
		while (true) {
			LocalDate monday = LocalDate.of(2070, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(0, 3650))
					.with(DayOfWeek.MONDAY);
			if (fixture.count("select count(*) from exemption_period where week_start in (?, ?)", monday,
					monday.plusWeeks(1)) == 0) {
				return monday;
			}
		}
	}

}
