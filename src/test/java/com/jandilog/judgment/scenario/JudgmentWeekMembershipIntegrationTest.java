package com.jandilog.judgment.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.team.service.TeamLeaveService;
import com.jandilog.testsupport.judgment.JudgmentFixture.WarningRow;
import com.jandilog.testsupport.judgment.JudgmentPipelineIntegrationTest;

// 실전 공격 S2-08 재현과 회귀: 판정 대상은 그 주(월 00:00~일 23:59:59)에 하루라도 그 팀 소속이었던 회원이다
// (2026-12-09 사용자 결정, Q-04 변경). 탈퇴·재참가로 그 주 판정을 피할 수 없다
class JudgmentWeekMembershipIntegrationTest extends JudgmentPipelineIntegrationTest {

	@Autowired
	private TeamLeaveService teamLeaveService;

	@Test
	void 일요일_밤에_탈퇴하고_월요일에_초대코드로_다시_들어와도_그_주는_판정되고_미달_경고를_받는다() {
		long teamA = team(outsider());
		Person attacker = settled("attacker", teamA);
		plan(attacker, "-P");

		clockAt(at(0, 6, 23, 50));
		teamLeaveService.leave(attacker.id(), teamA);
		join(attacker, teamA, at(1, 0, 0, 1));

		mondayRun(0);

		assertStatus(attacker, 0, "FAIL");
		assertThat(row(attacker, 0).skipReason()).isNull();
		assertThat(fixture.judgmentTeamIds(row(attacker, 0).id())).containsExactly(teamA);
		WarningRow warning = warningOf(attacker, 0);
		assertThat(warning.deletedAt()).isNull();
		assertThat(fixture.warningTeamIds(warning.id())).containsExactly(teamA);
		assertState("w0", attacker, 1, 0);
		// 다시 들어온 주도 정상 판정이다(첫 참가 주는 계정 생애 한 번)
		mondayRun(1);
		assertStatus(attacker, 1, "PASS");
	}

	@Test
	void 일요일에_탈퇴하고_돌아오지_않아도_그_주는_판정되고_다음_주부터_팀_없음으로_제외된다() {
		long teamA = team(outsider());
		Person leaver = settled("leaver", teamA);
		plan(leaver, "--");

		clockAt(at(0, 6, 12, 0));
		teamLeaveService.leave(leaver.id(), teamA);

		mondayRun(0);
		assertStatus(leaver, 0, "FAIL");
		assertThat(fixture.warningTeamIds(warningOf(leaver, 0).id())).containsExactly(teamA);
		mondayRun(1);
		assertStatus(leaver, 1, "EXCLUDED");
		assertThat(row(leaver, 1).skipReason()).isEqualTo("NO_TEAM");
		// 자진 탈퇴는 경고를 그대로 둔다
		assertState("w1", leaver, 1, 0);
	}

	@Test
	void 주_시작_시각에_정확히_나간_팀과_주가_끝난_뒤_들어온_팀은_그_주_소속이_아니다() {
		long teamA = team(outsider());
		long teamB = team(outsider());
		Person person = person("boundary", LocalDateTime.of(2035, 1, 1, 9, 0));
		insertMembership(teamA, person, LocalDateTime.of(2035, 1, 1, 9, 0), week(1).atStartOfDay());
		insertMembership(teamB, person, week(2).atStartOfDay(), null);
		plan(person, "---");

		mondayRun(0);
		mondayRun(1);
		mondayRun(2);

		assertStatus(person, 0, "FAIL");
		assertThat(fixture.judgmentTeamIds(row(person, 0).id())).containsExactly(teamA);
		assertThat(row(person, 1).skipReason()).isEqualTo("NO_TEAM");
		assertThat(fixture.judgmentTeamIds(row(person, 1).id())).isEmpty();
		assertStatus(person, 2, "FAIL");
		assertThat(fixture.judgmentTeamIds(row(person, 2).id())).containsExactly(teamB);
	}

	@Test
	void 주_중간에_팀을_옮기면_두_팀_모두_카테고리가_되고_자진_탈퇴한_팀도_남는다() {
		long teamA = team(outsider());
		long teamB = team(outsider());
		Person mover = settled("mover", teamA);
		plan(mover, "-");

		clockAt(at(0, 2, 10, 0));
		teamLeaveService.leave(mover.id(), teamA);
		join(mover, teamB, at(0, 3, 10, 0));

		mondayRun(0);

		assertThat(fixture.judgmentTeamIds(row(mover, 0).id())).containsExactlyInAnyOrder(teamA, teamB);
		WarningRow warning = warningOf(mover, 0);
		assertThat(fixture.warningTeamIds(warning.id())).containsExactlyInAnyOrder(teamA, teamB);
		assertThat(fixture.countRemovedWarningTeams(warning.id())).isZero();
		assertState("w0", mover, 1, 0);
	}

	@Test
	void 주_중간에_추방된_팀은_카테고리에서_빠지고_남은_팀이_있으면_경고가_살아_있다() {
		long leaderA = outsider();
		long teamA = team(leaderA);
		long teamB = team(outsider());
		Person kicked = settled("kicked", teamA, teamB);
		plan(kicked, "-");

		clockAt(at(0, 2, 10, 0));
		teamLeaveService.kick(leaderA, teamA, kicked.id());

		mondayRun(0);

		assertThat(fixture.judgmentTeamIds(row(kicked, 0).id())).containsExactlyInAnyOrder(teamA, teamB);
		WarningRow warning = warningOf(kicked, 0);
		assertThat(warning.deletedAt()).isNull();
		assertThat(fixture.countRemovedWarningTeams(warning.id())).isEqualTo(1);
		assertState("w0", kicked, 1, 0);
	}

	// S2-06c(2026-12-09 사용자 결정): 팀 삭제로 카테고리를 빼는 것은 삭제 시각보다 먼저 만든 경고에만 적용한다
	@Test
	void 주_중간에_팀이_삭제되면_그_주는_판정되고_미달_경고는_삭제된_팀_카테고리를_둔_유효_경고다() {
		long leader = outsider();
		long teamA = team(leader);
		Person member = settled("member", teamA);
		plan(member, "--");

		clockAt(at(0, 2, 10, 0));
		teamLeaveService.delete(leader, teamA);

		mondayRun(0);
		assertStatus(member, 0, "FAIL");
		WarningRow warning = warningOf(member, 0);
		assertThat(warning.deletedAt()).isNull();
		assertThat(fixture.warningTeamIds(warning.id())).containsExactly(teamA);
		assertThat(fixture.countRemovedWarningTeams(warning.id())).isZero();
		assertState("w0", member, 1, 0);
		mondayRun(1);
		assertThat(row(member, 1).skipReason()).isEqualTo("NO_TEAM");
		assertState("w1", member, 1, 0);
	}

	@Test
	void 주가_끝난_뒤_판정_전에_팀을_지우고_새_팀으로_모여도_그_주_경고는_유효하다() {
		long leader = outsider();
		long teamA = team(leader);
		Person member = settled("member", teamA);
		plan(member, "--");

		// 월요일 03:00: 아직 경고가 없어 팀장이 지울 수 있다
		clockAt(at(1, 0, 3, 0));
		teamLeaveService.delete(leader, teamA);
		long teamB = team(outsider());
		join(member, teamB, at(1, 0, 3, 5));

		mondayRun(0);
		assertStatus(member, 0, "FAIL");
		assertThat(fixture.judgmentTeamIds(row(member, 0).id())).containsExactly(teamA);
		WarningRow warning = warningOf(member, 0);
		assertThat(warning.deletedAt()).isNull();
		assertThat(fixture.warningTeamIds(warning.id())).containsExactly(teamA);
		assertThat(fixture.countRemovedWarningTeams(warning.id())).isZero();
		assertState("w0", member, 1, 0);
	}

	@Test
	void 탈퇴와_재참가를_반복해도_첫_참가_주로_다시_빠지지_않는다() {
		long teamA = team(outsider());
		LocalDateTime firstJoined = at(0, 1, 9, 0);
		Person hopper = person("hopper", firstJoined);
		join(hopper, teamA, firstJoined);
		plan(hopper, "---");

		clockAt(at(0, 4, 9, 0));
		teamLeaveService.leave(hopper.id(), teamA);
		join(hopper, teamA, at(1, 0, 9, 0));
		clockAt(at(1, 4, 9, 0));
		teamLeaveService.leave(hopper.id(), teamA);
		join(hopper, teamA, at(2, 0, 9, 0));

		mondayRuns(0, 2);

		assertThat(row(hopper, 0).skipReason()).isEqualTo("FIRST_WEEK");
		assertStatus(hopper, 1, "FAIL");
		assertStatus(hopper, 2, "FAIL");
		assertState("w2", hopper, 2, 0);
	}

	private void insertMembership(long teamId, Person person, LocalDateTime joinedAt, LocalDateTime leftAt) {
		jdbc.update("insert into team_member (team_id, member_id, joined_at, left_at, leave_type, joined_by)"
				+ " values (?, ?, ?, ?, ?, 'INVITE_CODE')", teamId, person.id(), joinedAt, leftAt,
				leftAt == null ? null : "SELF");
	}

}
