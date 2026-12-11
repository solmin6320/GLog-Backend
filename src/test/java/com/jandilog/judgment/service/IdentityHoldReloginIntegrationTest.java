package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.common.security.OAuthLoginSuccessHandler;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.testsupport.admin.AdminIntegrationTest;
import com.jandilog.testsupport.auth.MemberFixture.MemberRow;
import com.jandilog.testsupport.auth.OAuthLoginDriver;
import com.jandilog.testsupport.auth.OAuthLoginDriver.LoginResult;

// 다시 로그인하면 아이디 불일치 보류 중 조회 한도 안의 주를 다시 판정한다 (Q-S06, 2026-12-12 사용자 결정).
// 로그인 커밋 뒤 별도 스레드에서 돌아 결과를 기다려 확인한다. 날짜는 공유 DB와 겹치지 않게 먼 미래(2043년)로 잡는다
class IdentityHoldReloginIntegrationTest extends AdminIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 지난 주(월요일 판정 대상)와 그 앞 주. 오늘은 LAST_WEEK 다음 주 수요일
	private static final LocalDate LAST_WEEK = JudgmentWeek.mondayOf(LocalDate.of(2043, 3, 9));
	private static final LocalDate PREV_WEEK = LAST_WEEK.minusWeeks(1);
	// 오늘에서 70일 넘게 지난 주: 조회 한도(62일) 밖
	private static final LocalDate EXPIRED_WEEK = LAST_WEEK.minusWeeks(10);

	@Autowired
	private OAuthLoginSuccessHandler successHandler;
	@Autowired
	private IdentityHoldRejudgeService rejudgeService;

	private OAuthLoginDriver driver;

	@BeforeEach
	void setUp() {
		clock.fixAt(LAST_WEEK.plusWeeks(1).plusDays(2).atTime(10, 0).atZone(KST).toInstant());
		driver = new OAuthLoginDriver(successHandler);
	}

	@Test
	@DisplayName("아이디를 바꿔 보류된 회원이 새 아이디로 다시 로그인하면 한도 안 보류가 통과·미달로 확정된다")
	void reloginSettlesHoldsWithinLimit() {
		long member = activeMember();
		long team = team();
		MemberRow before = members.find(member).orElseThrow();
		// 옛 아이디로는 GitHub에서 사용자를 못 찾아 두 주가 보류됐다
		grassClient.failFor(before.githubLogin(), HoldReason.IDENTITY_MISMATCH);
		long passWeek = hold(member, PREV_WEEK, team);
		long failWeek = hold(member, LAST_WEEK, team);
		// 통과 조건: 인증일 3일 이상(가짜 클라이언트는 매일 잔디) + 기록글 1개. LAST_WEEK에는 글이 없어 미달
		data.postIndexRecord(member, PREV_WEEK.plusDays(1));

		String newLogin = members.uniqueLogin();
		LoginResult login = driver.login(before.githubId(), newLogin, null);

		assertThat(login.code()).isNotNull();
		awaitUntil(() -> !"HOLD".equals(data.judgmentStatus(failWeek)));
		assertThat(members.find(member).orElseThrow().githubLogin()).isEqualTo(newLogin);
		assertThat(data.judgmentStatus(passWeek)).isEqualTo("PASS");
		assertThat(data.judgmentStatus(failWeek)).isEqualTo("FAIL");
		assertThat(warningCount(member, LAST_WEEK)).isEqualTo(1);
		assertThat(warningCount(member, PREV_WEEK)).isZero();
		// 오래된 주의 조회가 오늘까지 덮는 캐시를 남겨 두 주에 GitHub를 한 번만 부른다
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	@Test
	@DisplayName("조회 한도 밖 아이디 불일치 보류는 다시 로그인해도 건드리지 않는다")
	void reloginLeavesExpiredHoldsAlone() {
		long member = activeMember();
		long team = team();
		MemberRow before = members.find(member).orElseThrow();
		long expired = hold(member, EXPIRED_WEEK, team);
		long inLimit = hold(member, LAST_WEEK, team);
		data.postIndexRecord(member, LAST_WEEK.plusDays(1));

		driver.login(before.githubId(), members.uniqueLogin(), null);

		awaitUntil(() -> !"HOLD".equals(data.judgmentStatus(inLimit)));
		assertThat(data.judgmentStatus(inLimit)).isEqualTo("PASS");
		assertThat(data.judgmentStatus(expired)).isEqualTo("HOLD");
		assertThat(holdReason(expired)).isEqualTo("IDENTITY_MISMATCH");
		assertThat(warningCount(member, EXPIRED_WEEK)).isZero();
	}

	@Test
	@DisplayName("한도 밖 보류만 있으면 GitHub를 부르지 않고 아무 주도 다시 판정하지 않는다")
	void expiredOnlyCallsNothing() {
		long member = activeMember();
		long team = team();
		long expired = hold(member, EXPIRED_WEEK, team);

		IdentityHoldRejudgeService.Result result = rejudgeService.rejudge(member);

		assertThat(result.attempted()).isZero();
		assertThat(grassClient.calls()).isZero();
		assertThat(data.judgmentStatus(expired)).isEqualTo("HOLD");
	}

	@Test
	@DisplayName("새 아이디로도 여전히 불일치면 보류를 그대로 두고 첫 주에서 멈춰 GitHub를 한 번만 부른다")
	void stillMismatchKeepsHolds() {
		long member = activeMember();
		long team = team();
		long prev = hold(member, PREV_WEEK, team);
		long last = hold(member, LAST_WEEK, team);
		grassClient.failFor(members.find(member).orElseThrow().githubLogin(), HoldReason.IDENTITY_MISMATCH);

		IdentityHoldRejudgeService.Result result = rejudgeService.rejudge(member);

		assertThat(result.attempted()).isEqualTo(1);
		assertThat(result.resolved()).isZero();
		assertThat(result.stillHold()).isTrue();
		assertThat(grassClient.calls()).isEqualTo(1);
		assertThat(data.judgmentStatus(prev)).isEqualTo("HOLD");
		assertThat(holdReason(prev)).isEqualTo("IDENTITY_MISMATCH");
		assertThat(data.judgmentStatus(last)).isEqualTo("HOLD");
		assertThat(holdReason(last)).isEqualTo("IDENTITY_MISMATCH");
	}

	@Test
	@DisplayName("같은 회원이 동시에 여러 번 로그인해도 재판정은 한 번만 돌고 GitHub도 한 번만 부른다")
	void concurrentLoginsRejudgeOnce() throws Exception {
		long member = activeMember();
		long team = team();
		MemberRow before = members.find(member).orElseThrow();
		long last = hold(member, LAST_WEEK, team);
		data.postIndexRecord(member, LAST_WEEK.plusDays(1));
		String newLogin = members.uniqueLogin();
		// 첫 재판정이 GitHub 조회에서 멈춰 있는 동안 나머지 로그인이 모두 끝나게 한다
		CountDownLatch fetching = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		grassClient.beforeFetch(() -> {
			fetching.countDown();
			awaitLatch(release);
		});

		LoginResult first = driver.login(before.githubId(), newLogin, null);
		assertThat(fetching.await(10, TimeUnit.SECONDS)).isTrue();
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			List<Future<LoginResult>> logins = new ArrayList<>();
			for (int i = 0; i < 4; i++) {
				logins.add(pool.submit(() -> driver.login(before.githubId(), newLogin, null)));
			}
			assertThat(first.code()).isNotNull();
			for (Future<LoginResult> login : logins) {
				assertThat(login.get(10, TimeUnit.SECONDS).code()).isNotNull();
			}
		}
		finally {
			release.countDown();
			pool.shutdown();
		}

		awaitUntil(() -> !"HOLD".equals(data.judgmentStatus(last)));
		assertThat(data.judgmentStatus(last)).isEqualTo("PASS");
		assertThat(grassClient.calls()).isEqualTo(1);
		// 끝난 뒤의 로그인은 남은 보류가 없어 GitHub를 부르지 않는다
		IdentityHoldRejudgeService.Result after = rejudgeService.rejudge(member);
		assertThat(after.attempted()).isZero();
		assertThat(grassClient.calls()).isEqualTo(1);
	}

	private long team() {
		long leader = activeMember();
		return data.team(data.uniqueName("재로그인팀"), true, leader);
	}

	private long hold(long member, LocalDate week, long team) {
		long judgmentId = data.hold(member, week, "IDENTITY_MISMATCH", 0);
		data.judgmentTeam(judgmentId, team);
		return judgmentId;
	}

	private String holdReason(long judgmentId) {
		return jdbc.queryForObject("select hold_reason from weekly_judgment where id = ?", String.class, judgmentId);
	}

	private int warningCount(long member, LocalDate week) {
		Integer count = jdbc.queryForObject("select count(*) from warning where member_id = ? and week_start = ?",
				Integer.class, member, week);
		return count == null ? 0 : count;
	}

	private static void awaitUntil(BooleanSupplier condition) {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("재로그인 재판정이 10초 안에 끝나지 않았어요");
			}
			try {
				Thread.sleep(50);
			}
			catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		}
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

}
