package com.jandilog.exemption;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.exemption.service.ExemptionPeriodService;
import com.jandilog.testsupport.exemption.ExemptionIntegrationTest;

// Q-14 (2026-12-10): 개인 면제 승인·거절과 면제 기간 등록·수정·삭제를 admin_action_log에 같은 트랜잭션으로 남긴다.
// 면제 기간은 전체 회원에 걸리므로 예약 범위(2046~2049년) 주차만 쓴다
class ExemptionAdminActionLogIntegrationTest extends ExemptionIntegrationTest {

	@Autowired
	private ExemptionPeriodService periodService;
	@Autowired
	private PlatformTransactionManager transactionManager;

	private static final LocalDate WEEK = monday(2048, 5, 4);

	@BeforeEach
	void fixClock() {
		fixClockAt(WEEK.plusWeeks(10).atTime(10, 0));
	}

	private List<Map<String, Object>> logs() {
		return jdbc.queryForList("select action, target_type, target_id, reason from admin_action_log "
				+ "where admin_id = ? order by id", adminId);
	}

	private static Map<String, Object> log(String action, String targetType, long targetId, String reason) {
		java.util.HashMap<String, Object> row = new java.util.HashMap<>();
		row.put("action", action);
		row.put("target_type", targetType);
		row.put("target_id", Long.toString(targetId));
		row.put("reason", reason);
		return row;
	}

	private long pendingRequest(LocalDate week) {
		long leader = activeMember();
		long team = newTeam("기록팀", leader);
		long mate = activeMember();
		join(team, mate);
		return requestPersonal(leader, team, mate, week, "가족 행사").path("id").asLong();
	}

	@Test
	@DisplayName("개인 면제를 승인하면 승인한 관리자와 요청 id가 남는다")
	void approvalIsLogged() {
		long request = pendingRequest(WEEK);

		approve(request);

		assertThat(logs()).containsExactly(log("APPROVE_PERSONAL_EXEMPTION", "PERSONAL_EXEMPTION", request, null));
		assertThat(jdbc.queryForObject("select created_at from admin_action_log where admin_id = ?",
				java.time.LocalDateTime.class, adminId)).isEqualTo(WEEK.plusWeeks(10).atTime(10, 0));
	}

	@Test
	@DisplayName("개인 면제를 거절하면 거절 사유(앞뒤 공백 제거)와 함께 남는다")
	void rejectionIsLoggedWithReason() {
		long request = pendingRequest(WEEK);

		dataOf(asAdmin(REJECT, Map.of("id", Long.toString(request), "reason", "  근거 부족  ")));

		assertThat(logs()).containsExactly(log("REJECT_PERSONAL_EXEMPTION", "PERSONAL_EXEMPTION", request, "근거 부족"));
	}

	@Test
	@DisplayName("처리에 실패한 승인·거절(사유 없음·이미 처리·없는 요청)은 남지 않는다")
	void failedHandlingIsNotLogged() {
		long request = pendingRequest(WEEK);

		assertThat(asAdmin(REJECT, Map.of("id", Long.toString(request), "reason", "  ")).errorCode())
				.isEqualTo("REJECT_REASON_REQUIRED");
		assertThat(asAdmin(APPROVE, Map.of("id", "999999999999")).errorCode()).isEqualTo("NOT_FOUND");
		assertThat(actionLogCount(adminId)).isZero();

		approve(request);
		assertThat(asAdmin(APPROVE, idVariables(request)).errorCode()).isEqualTo("ALREADY_HANDLED");
		assertThat(asAdmin(REJECT, Map.of("id", Long.toString(request), "reason", "늦은 거절")).errorCode())
				.isEqualTo("ALREADY_HANDLED");

		assertThat(logs()).containsExactly(log("APPROVE_PERSONAL_EXEMPTION", "PERSONAL_EXEMPTION", request, null));
	}

	@Test
	@DisplayName("면제 기간 등록·수정(주 그대로·주 변경)·삭제가 차례로 남는다")
	void periodLifecycleIsLogged() {
		long id = createPeriod(WEEK, "명절").path("id").asLong();

		dataOf(asAdmin(UPDATE_PERIOD, Map.of("id", Long.toString(id), "input",
				Map.of("weekStart", WEEK.toString(), "reason", "명절 연휴"))));
		dataOf(asAdmin(UPDATE_PERIOD, Map.of("id", Long.toString(id), "input",
				Map.of("weekStart", WEEK.plusWeeks(1).toString(), "reason", "명절 연휴"))));
		JsonNode deleted = dataOf(asAdmin(DELETE_PERIOD, idVariables(id)));

		assertThat(deleted.path("deleteExemptionPeriod").asBoolean()).isTrue();
		assertThat(logs()).containsExactly(log("CREATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null),
				log("UPDATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null),
				log("UPDATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null),
				log("DELETE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null));
	}

	@Test
	@DisplayName("실패한 면제 기간 등록·수정·삭제(중복 주·없는 행·입력 오류)는 남지 않는다")
	void failedPeriodChangesAreNotLogged() {
		long id = createPeriod(WEEK, "명절").path("id").asLong();
		long other = createPeriod(WEEK.plusWeeks(2), "다른 주").path("id").asLong();

		assertThat(createPeriodRaw(WEEK, "중복").errorCode()).isEqualTo("EXEMPTION_PERIOD_DUPLICATE");
		assertThat(asAdmin(UPDATE_PERIOD, Map.of("id", Long.toString(id), "input",
				Map.of("weekStart", WEEK.plusWeeks(2).toString(), "reason", "겹침"))).errorCode())
				.isEqualTo("EXEMPTION_PERIOD_DUPLICATE");
		assertThat(asAdmin(UPDATE_PERIOD, Map.of("id", Long.toString(id), "input",
				Map.of("weekStart", WEEK.toString(), "reason", " "))).errorCode()).isEqualTo("REASON_REQUIRED");
		assertThat(asAdmin(DELETE_PERIOD, Map.of("id", "999999999999")).errorCode()).isEqualTo("NOT_FOUND");

		assertThat(logs()).containsExactly(log("CREATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null),
				log("CREATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", other, null));
	}

	@Test
	@DisplayName("같은 면제 기간을 동시에 지우면 늦은 요청은 NOT_FOUND이고 기록은 먼저 지운 1건만 남는다 (Q-S05)")
	void concurrentDeleteLoserGetsNotFound() throws Exception {
		long id = createPeriod(WEEK, "명절").path("id").asLong();
		CountDownLatch deleted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		// 먼저 지운 트랜잭션이 커밋하지 않고 행 잠금을 쥔 채 기다린다
		CompletableFuture<Void> first = CompletableFuture.runAsync(() -> new TransactionTemplate(transactionManager)
				.executeWithoutResult(status -> {
					periodService.delete(adminId, Long.toString(id));
					deleted.countDown();
					try {
						release.await(10, TimeUnit.SECONDS);
					}
					catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}));
		assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
		CompletableFuture<Throwable> second = CompletableFuture
				.supplyAsync(() -> catchThrowable(() -> periodService.delete(adminId, Long.toString(id))));
		// 늦은 요청이 행을 읽고 삭제 잠금을 기다리게 둔 뒤 앞 트랜잭션을 커밋한다
		Thread.sleep(500);
		release.countDown();
		first.get(10, TimeUnit.SECONDS);
		Throwable loser = second.get(10, TimeUnit.SECONDS);

		assertThat(loser).isInstanceOf(ApiException.class);
		assertThat(((ApiException) loser).getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND);
		assertThat(logs()).containsExactly(log("CREATE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null),
				log("DELETE_EXEMPTION_PERIOD", "EXEMPTION_PERIOD", id, null));
	}

	@Test
	@DisplayName("일반 회원은 면제 기간·개인 면제를 다룰 수 없고 기록도 남지 않는다")
	void membersCannotHandleExemptions() {
		long request = pendingRequest(WEEK);
		long member = activeMember();

		assertThat(asMember(member, APPROVE, idVariables(request)).errorCode()).isEqualTo("FORBIDDEN");
		assertThat(asMember(member, CREATE_PERIOD, periodInput(WEEK, "명절")).errorCode()).isEqualTo("FORBIDDEN");

		assertThat(jdbc.queryForObject("select count(*) from admin_action_log where admin_id = ?", Integer.class,
				member)).isZero();
		assertThat(personalExemptionStatus(request)).isEqualTo("PENDING");
	}

}
