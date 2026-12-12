package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.service.MemberApprovalService;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 관리자 둘 이상이 같은 회원을 동시에 처리해도 한 번만 적용된다 (조건부 UPDATE).
// 거절은 가입 승인제 폐지 1단계(2026-12-12)로 항상 CONFLICT
class MemberApprovalConcurrencyIntegrationTest extends ApprovalIntegrationTest {

	private enum Outcome {
		SUCCESS, CONFLICT, OTHER
	}

	@Autowired
	private MemberApprovalService approvalService;

	// 모든 작업이 배리어를 같이 넘은 뒤 동시에 시작한다
	private List<Outcome> runTogether(List<Callable<Object>> tasks) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
		try {
			CyclicBarrier barrier = new CyclicBarrier(tasks.size());
			List<Future<Outcome>> futures = new ArrayList<>();
			for (Callable<Object> task : tasks) {
				futures.add(pool.submit(() -> {
					barrier.await(10, TimeUnit.SECONDS);
					try {
						task.call();
						return Outcome.SUCCESS;
					} catch (ApiException e) {
						return e.getErrorCode() == ErrorCode.CONFLICT ? Outcome.CONFLICT : Outcome.OTHER;
					}
				}));
			}
			List<Outcome> outcomes = new ArrayList<>();
			for (Future<Outcome> future : futures) {
				outcomes.add(future.get(60, TimeUnit.SECONDS));
			}
			return outcomes;
		} finally {
			pool.shutdownNow();
		}
	}

	private static long count(List<Outcome> outcomes, Outcome kind) {
		return outcomes.stream().filter(o -> o == kind).count();
	}

	@Test
	void 같은_회원을_동시에_승인하면_한_번만_성공한다() throws Exception {
		for (int round = 0; round < 5; round++) {
			long id = members.pending();
			List<Callable<Object>> tasks = new ArrayList<>();
			for (int i = 0; i < 8; i++) {
				tasks.add(() -> approvalService.approve(Long.toString(id)));
			}

			List<Outcome> outcomes = runTogether(tasks);

			assertThat(count(outcomes, Outcome.SUCCESS)).isEqualTo(1);
			assertThat(count(outcomes, Outcome.CONFLICT)).isEqualTo(7);
			assertThat(members.find(id).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
		}
	}

	@Test
	void 같은_회원을_동시에_거절해도_모두_CONFLICT이고_상태와_로그는_그대로다() throws Exception {
		long otherAdmin = members.admin();
		long id = members.pending();
		List<Callable<Object>> tasks = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			long admin = i % 2 == 0 ? adminId : otherAdmin;
			tasks.add(() -> approvalService.reject(admin, Long.toString(id)));
		}

		List<Outcome> outcomes = runTogether(tasks);

		assertThat(count(outcomes, Outcome.CONFLICT)).isEqualTo(8);
		assertThat(members.find(id).orElseThrow().status()).isEqualTo(MemberStatus.PENDING);
		assertThat(members.countActionLogs(id)).isZero();
	}

	@Test
	void 승인과_거절이_겹치면_승인만_성공하고_로그는_남지_않는다() throws Exception {
		for (int round = 0; round < 10; round++) {
			long id = members.pending();
			List<Callable<Object>> tasks = List.of(
					() -> approvalService.approve(Long.toString(id)),
					() -> approvalService.reject(adminId, Long.toString(id)));

			List<Outcome> outcomes = runTogether(tasks);

			assertThat(outcomes).as("round %d", round).containsExactly(Outcome.SUCCESS, Outcome.CONFLICT);
			assertThat(members.find(id).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
			assertThat(members.find(id).orElseThrow().approvedAt()).isNotNull();
			assertThat(members.countActionLogs(id)).isZero();
		}
	}

	@Test
	void HTTP로도_동시_승인과_거절은_승인_한_번만_성공한다() throws Exception {
		String otherAdminToken = tokenOf(members.admin());
		for (int round = 0; round < 5; round++) {
			long id = members.pending();
			List<Callable<Object>> tasks = List.of(
					() -> require(approve(adminToken, id)),
					() -> require(reject(otherAdminToken, id)),
					() -> require(approve(otherAdminToken, id)),
					() -> require(reject(adminToken, id)));

			List<Outcome> outcomes = runTogether(tasks);

			assertThat(count(outcomes, Outcome.SUCCESS)).as("round %d", round).isEqualTo(1);
			assertThat(count(outcomes, Outcome.CONFLICT)).as("round %d", round).isEqualTo(3);
			assertThat(outcomes.get(1)).isEqualTo(Outcome.CONFLICT);
			assertThat(outcomes.get(3)).isEqualTo(Outcome.CONFLICT);
			assertThat(members.find(id).orElseThrow().status()).isEqualTo(MemberStatus.ACTIVE);
			assertThat(members.countActionLogs(id)).isZero();
		}
	}

	// GraphQL 응답을 ApiException으로 바꿔 runTogether가 같은 방식으로 세게 한다
	private Object require(GraphQlResponse response) {
		if (!response.hasErrors()) {
			return response;
		}
		String code = response.errorCode();
		ErrorCode errorCode = code == null ? ErrorCode.INTERNAL_ERROR : ErrorCode.valueOf(code);
		throw new ApiException(errorCode);
	}

}
