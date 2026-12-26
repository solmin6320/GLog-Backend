package com.jandilog.exemption;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.jandilog.judgment.service.MemberJudgmentService;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.exemption.ExemptionIntegrationTest;

// 개인 면제 취소: 요청한 팀장이 대기 중이거나 판정 전인 요청을 취소한다 (기능명세서 7장, 2026-12-26 사용자 결정)
class PersonalExemptionCancelIntegrationTest extends ExemptionIntegrationTest {

	private static final LocalDate WEEK = monday(2047, 9, 2);
	private static final String CANCEL = "mutation($id: ID!) { cancelPersonalExemption(id: $id) }";
	private static final String MINE = "{ myPersonalExemptionRequests { items { id status canCancel } } }";

	@Autowired
	private MemberJudgmentService memberJudgment;

	private long leader;
	private long mate;
	private long team;

	@BeforeEach
	void setUpTeam() {
		fixClockAt(WEEK.plusWeeks(2).atTime(10, 0));
		leader = activeMember();
		mate = activeMember();
		team = newTeam("취소팀", leader);
		join(team, mate);
	}

	private long request(long target) {
		return requestPersonal(leader, team, target, WEEK, "시험").path("id").asLong();
	}

	private GraphQlResponse cancel(long memberId, long id) {
		return asMember(memberId, CANCEL, idVariables(id));
	}

	private void assertCancelled(GraphQlResponse response) {
		assertThat(dataOf(response).path("cancelPersonalExemption").asBoolean()).isTrue();
	}

	private boolean canCancel(long id) {
		for (JsonNode item : dataOf(asMember(leader, MINE, Map.of())).path("myPersonalExemptionRequests").path("items")) {
			if (item.path("id").asLong() == id) {
				return item.path("canCancel").asBoolean();
			}
		}
		throw new AssertionError("목록에 없는 요청: " + id);
	}

	@Test
	@DisplayName("팀장은 본인과 팀원의 대기 중 요청을 취소하고, 같은 주를 다시 요청할 수 있다")
	void leaderCancelsPendingRequests() {
		long own = request(leader);
		long forMate = request(mate);
		assertThat(canCancel(own)).isTrue();

		assertCancelled(cancel(leader, own));
		assertCancelled(cancel(leader, forMate));

		assertThat(personalExemptionCount(leader) + personalExemptionCount(mate)).isZero();
		assertThat(request(leader)).isPositive();
		assertThat(cancel(leader, own).errorCode()).isEqualTo("NOT_FOUND");
	}

	@Test
	@DisplayName("승인된 면제도 판정 전이면 취소할 수 있고, 그 주는 다시 판정을 받는다")
	void approvedExemptionIsCancelledBeforeJudgment() {
		long id = request(mate);
		approve(id);
		assertThat(canCancel(id)).isTrue();

		assertCancelled(cancel(leader, id));

		assertThat(personalExemptionCount(mate)).isZero();
		assertThat(memberJudgment.judge(mate, WEEK).judgment().getStatus().name()).isEqualTo("FAIL");
	}

	@Test
	@DisplayName("보류 중인 주는 아직 판정이 없는 것이라 승인된 면제를 취소할 수 있다")
	void approvedExemptionIsCancelledWhileOnHold() {
		long holdId = data.hold(mate, WEEK, "API_ERROR", 0);
		long id = request(mate);
		approve(id);

		assertThat(canCancel(id)).isTrue();
		assertCancelled(cancel(leader, id));
		assertThat(judgmentStatus(holdId)).isEqualTo("HOLD");
	}

	@Test
	@DisplayName("면제로 판정이 확정된 뒤에는 취소할 수 없고 판정도 그대로다")
	void confirmedWeekCannotBeCancelled() {
		long id = request(mate);
		approve(id);
		long judgmentId = memberJudgment.judge(mate, WEEK).judgment().getId();

		assertThat(canCancel(id)).isFalse();
		assertThat(cancel(leader, id).errorCode()).isEqualTo("ALREADY_HANDLED");
		assertThat(personalExemptionStatus(id)).isEqualTo("APPROVED");
		assertThat(judgmentStatus(judgmentId)).isEqualTo("EXEMPT");
	}

	@Test
	@DisplayName("다른 주나 다른 회원의 판정은 취소에 영향을 주지 않는다")
	void otherJudgmentsDoNotBlockCancel() {
		data.pass(mate, WEEK.minusWeeks(1));
		data.pass(leader, WEEK);
		long id = request(mate);
		approve(id);
		// 같은 조회에 섞이도록 다른 회원의 지난주 승인 건도 둔다
		long other = requestPersonal(leader, team, leader, WEEK.minusWeeks(1), "병가").path("id").asLong();
		approve(other);

		assertThat(canCancel(id)).isTrue();
		assertThat(canCancel(other)).isTrue();
		assertCancelled(cancel(leader, id));
	}

	@Test
	@DisplayName("거절된 요청은 취소할 수 없다")
	void rejectedRequestCannotBeCancelled() {
		long id = request(mate);
		dataOf(asAdmin(REJECT, Map.of("id", Long.toString(id), "reason", "사유 부족")));

		assertThat(canCancel(id)).isFalse();
		assertThat(cancel(leader, id).errorCode()).isEqualTo("ALREADY_HANDLED");
		assertThat(personalExemptionStatus(id)).isEqualTo("REJECTED");
	}

	@Test
	@DisplayName("요청한 본인만 취소한다. 면제 대상 팀원·다른 회원·관리자는 거부하고 없는 요청은 NOT_FOUND다")
	void onlyRequesterCancels() {
		long id = request(mate);

		assertThat(cancel(mate, id).errorCode()).isEqualTo("FORBIDDEN");
		assertThat(cancel(activeMember(), id).errorCode()).isEqualTo("FORBIDDEN");
		assertThat(asAdmin(CANCEL, idVariables(id)).errorCode()).isEqualTo("FORBIDDEN");
		assertThat(graphQl.post(null, CANCEL, idVariables(id)).errorCode()).isEqualTo("UNAUTHENTICATED");
		assertThat(cancel(leader, 999_999_999_999L).errorCode()).isEqualTo("NOT_FOUND");
		assertThat(personalExemptionStatus(id)).isEqualTo("PENDING");
	}

	@Test
	@DisplayName("승인과 취소가 겹쳐도 하나씩 처리되고, 취소가 이긴 요청은 남지 않는다")
	void concurrentApproveAndCancelAreSerialized() {
		long id = request(mate);

		List<GraphQlResponse> results = runTogether(() -> cancel(leader, id), () -> asAdmin(APPROVE, idVariables(id)));

		assertCancelled(results.get(0));
		assertThat(results.get(1).errorCode()).isIn(null, "NOT_FOUND");
		assertThat(personalExemptionCount(mate)).isZero();
	}

}
