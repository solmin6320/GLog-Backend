package com.jandilog.exemption;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.exemption.ExemptionIntegrationTest;

import tools.jackson.databind.JsonNode;

// 면제 기간을 지우거나 옮기면 소급 면제한 판정을 되돌린다 (기능명세서 7장, E-45, 2027-01-02 사용자 결정)
class ExemptionPeriodRevertIntegrationTest extends ExemptionIntegrationTest {

	private static final LocalDate BASE = monday(2049, 3, 1);
	private static final String PREVIEW_CHANGE = """
			query($id: ID!, $weekStart: String) {
			  previewExemptionPeriodChange(id: $id, weekStart: $weekStart) {
			    keptNotJudged keptPersonal
			    items {
			      member { id } changes { weekStart currentStatus newStatus }
			      impact { onHold warningCountBefore warningCountAfter entersPenalty leavesPenalty recordOnly affectedWeeks }
			    }
			  }
			}
			""";

	private long leader;
	private long team;

	@BeforeEach
	void setUp() {
		fixClockAt(BASE.plusWeeks(20).atTime(10, 0));
		leader = activeMember();
		team = newTeam("되돌리기팀", leader);
	}

	@Test
	void 지우기_미리보기는_아무것도_바꾸지_않고_지운_결과와_같다() {
		LocalDate week = BASE.plusWeeks(2);
		long penalty = activeMember();
		long streak = activeMember();
		History fail = history(penalty, BASE, "F F F", team);
		History pass = history(streak, BASE, "F P P", team);
		long period = createPeriod(week, "중간고사").path("id").asLong();
		assertThat(state(penalty).warningCount()).isEqualTo(2);
		assertThat(state(streak).warningCount()).isEqualTo(1);
		String before = snapshot(penalty, streak);

		JsonNode preview = previewChange(period, null);

		assertThat(snapshot(penalty, streak)).isEqualTo(before);
		assertThat(periodCount(week)).isEqualTo(1);
		assertThat(preview.path("keptNotJudged").asInt()).isZero();
		assertThat(preview.path("keptPersonal").asInt()).isZero();
		assertThat(preview.path("items")).hasSize(2);
		JsonNode penaltyItem = impactOf(preview, penalty);
		assertChange(penaltyItem.path("changes").get(0), week, "EXEMPT", "FAIL");
		assertThat(penaltyItem.path("impact").path("warningCountBefore").asInt()).isEqualTo(2);
		assertThat(penaltyItem.path("impact").path("warningCountAfter").asInt()).isEqualTo(3);
		assertThat(penaltyItem.path("impact").path("entersPenalty").asBoolean()).isTrue();
		JsonNode streakItem = impactOf(preview, streak);
		assertChange(streakItem.path("changes").get(0), week, "EXEMPT", "PASS");
		assertThat(streakItem.path("impact").path("warningCountAfter").asInt()).isZero();

		delete(period);

		assertThat(judgmentStatus(fail.judgment(2))).isEqualTo("FAIL");
		assertThat(skipReason(fail.judgment(2))).isNull();
		assertThat(judgmentStatus(pass.judgment(2))).isEqualTo("PASS");
		assertThat(state(penalty).warningCount()).isEqualTo(3);
		assertThat(state(penalty).penaltyTarget()).isTrue();
		assertThat(state(streak).warningCount()).isZero();
		assertThat(warningRowCount(penalty)).isEqualTo(3);
		assertThat(correctionCount(fail.judgment(2))).isZero();
	}

	@Test
	void 처음부터_면제한_사람과_개인_면제가_있는_사람은_면제로_남는다() {
		long neverJudged = activeMember();
		long personal = activeMember();
		long corrected = activeMember();
		join(team, personal);
		History never = history(neverJudged, BASE, "E", team);
		History own = history(personal, BASE, "F", team);
		History byAdmin = history(corrected, BASE, "P", team);
		correct(byAdmin.judgment(0), "EXEMPT", "관리자 정정");
		long period = createPeriod(BASE, "방학").path("id").asLong();
		approve(requestPersonal(leader, team, personal, BASE, "병가").path("id").asLong());

		JsonNode preview = previewChange(period, null);

		assertThat(preview.path("items")).isEmpty();
		assertThat(preview.path("keptNotJudged").asInt()).isEqualTo(1);
		assertThat(preview.path("keptPersonal").asInt()).isEqualTo(1);

		delete(period);

		assertThat(judgmentStatus(never.judgment(0))).isEqualTo("EXEMPT");
		assertThat(skipReason(never.judgment(0))).isEqualTo("EXEMPTION_PERIOD");
		assertThat(judgmentStatus(own.judgment(0))).isEqualTo("EXEMPT");
		assertThat(skipReason(own.judgment(0))).isEqualTo("PERSONAL_EXEMPTION");
		assertThat(judgmentStatus(byAdmin.judgment(0))).isEqualTo("EXEMPT");
		assertThat(state(personal).warningCount()).isZero();
	}

	@Test
	void 옮기기_미리보기는_두_주의_변화를_함께_보이고_옮긴_결과와_같다() {
		LocalDate to = BASE.plusWeeks(1);
		long both = activeMember();
		long onlyNew = activeMember();
		History bothHistory = history(both, BASE, "F P P", team);
		History newHistory = history(onlyNew, to, "F", team);
		long period = createPeriod(BASE, "방학").path("id").asLong();
		assertThat(state(both).warningCount()).isZero();

		JsonNode preview = previewChange(period, to.toString());

		JsonNode item = impactOf(preview, both);
		assertThat(item.path("changes")).hasSize(2);
		assertChange(item.path("changes").get(0), BASE, "EXEMPT", "FAIL");
		assertChange(item.path("changes").get(1), to, "PASS", "EXEMPT");
		assertThat(item.path("impact").path("affectedWeeks").asInt()).isEqualTo(2);
		assertThat(impactOf(preview, onlyNew).path("changes")).hasSize(1);

		assertThat(move(period, to).hasErrors()).isFalse();

		assertThat(judgmentStatus(bothHistory.judgment(0))).isEqualTo("FAIL");
		assertThat(judgmentStatus(bothHistory.judgment(1))).isEqualTo("EXEMPT");
		assertThat(judgmentStatus(newHistory.judgment(0))).isEqualTo("EXEMPT");
		assertThat(state(both).warningCount()).isEqualTo(item.path("impact").path("warningCountAfter").asInt())
				.isEqualTo(1);
		// 다시 옮겨 와도 처음과 같다
		assertThat(move(period, BASE).hasErrors()).isFalse();
		assertThat(judgmentStatus(bothHistory.judgment(0))).isEqualTo("EXEMPT");
		assertThat(judgmentStatus(bothHistory.judgment(1))).isEqualTo("PASS");
		assertThat(judgmentStatus(newHistory.judgment(0))).isEqualTo("FAIL");
	}

	@Test
	void 면제_중에_관리자가_정정한_판정은_지워도_그대로다() {
		long member = activeMember();
		History history = history(member, BASE, "F", team);
		long period = createPeriod(BASE, "방학").path("id").asLong();
		correct(history.judgment(0), "PASS", "잘못된 미달");

		assertThat(previewChange(period, null).path("items")).isEmpty();
		delete(period);

		assertThat(judgmentStatus(history.judgment(0))).isEqualTo("PASS");
	}

	@Test
	void 동시에_다른_주로_옮겨도_마지막_주만_면제로_남는다() {
		long member = activeMember();
		History history = history(member, BASE, "P F P", team);
		long period = createPeriod(BASE, "방학").path("id").asLong();

		List<GraphQlResponse> results = runTogether(() -> move(period, BASE.plusWeeks(1)),
				() -> move(period, BASE.plusWeeks(2)));

		assertThat(results).noneMatch(GraphQlResponse::hasErrors);
		LocalDate last = jdbc.queryForObject("select week_start from exemption_period where id = ?", LocalDate.class,
				period);
		String[] original = {"PASS", "FAIL", "PASS"};
		for (int i = 0; i < original.length; i++) {
			assertThat(judgmentStatus(history.judgment(i)))
					.isEqualTo(BASE.plusWeeks(i).equals(last) ? "EXEMPT" : original[i]);
		}
	}

	@Test
	void 미리보기는_잘못된_값을_거부하고_관리자만_본다() {
		long period = createPeriod(BASE, "방학").path("id").asLong();
		createPeriod(BASE.plusWeeks(1), "다른 기간");

		assertThat(previewRaw(Long.toString(period), BASE.plusWeeks(1).toString()).errorCode())
				.isEqualTo("EXEMPTION_PERIOD_DUPLICATE");
		assertThat(previewRaw(Long.toString(period), BASE.plusDays(1).toString()).errorCode())
				.isEqualTo("INVALID_INPUT");
		assertThat(previewRaw("999999999999", null).errorCode()).isEqualTo("NOT_FOUND");
		assertThat(previewChange(period, BASE.toString()).path("items")).isEmpty();
		assertThat(asMember(leader, PREVIEW_CHANGE, Map.of("id", Long.toString(period))).errorCode())
				.isEqualTo("FORBIDDEN");
	}

	private GraphQlResponse previewRaw(String id, String weekStart) {
		return asAdmin(PREVIEW_CHANGE, weekStart == null ? Map.of("id", id) : Map.of("id", id, "weekStart", weekStart));
	}

	private JsonNode previewChange(long id, String weekStart) {
		return dataOf(previewRaw(Long.toString(id), weekStart)).path("previewExemptionPeriodChange");
	}

	private void delete(long id) {
		assertThat(dataOf(asAdmin(DELETE_PERIOD, idVariables(id))).path("deleteExemptionPeriod").asBoolean()).isTrue();
	}

	private GraphQlResponse move(long id, LocalDate week) {
		return asAdmin(UPDATE_PERIOD, Map.of("id", Long.toString(id), "input",
				Map.of("weekStart", week.toString(), "reason", "옮김")));
	}

	private static void assertChange(JsonNode change, LocalDate week, String current, String next) {
		assertThat(change.path("weekStart").asString()).isEqualTo(week.toString());
		assertThat(change.path("currentStatus").asString()).isEqualTo(current);
		assertThat(change.path("newStatus").asString()).isEqualTo(next);
	}

}
