package com.jandilog.judgment.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.judgment.dto.ActivityBanner;
import com.jandilog.judgment.dto.WeeklyActivityResponse;
import com.jandilog.judgment.service.WeeklyActivityService;
import com.jandilog.profile.dto.ProfileJudgmentResult;
import com.jandilog.profile.dto.ProfileJudgmentWeek;
import com.jandilog.profile.service.ProfileJudgmentHistoryService;
import com.jandilog.team.service.TeamLeaveService;
import com.jandilog.testsupport.judgment.JudgmentPipelineIntegrationTest;

// 주간 활동 inTeam은 "그 주가 판정 대상인가"다: 그 주(이번 주는 지금까지)에 하루라도 팀 소속이었으면 true (Q-04, 2026-12-09 변경).
// 판정 행이 있는 주는 판정에 쓴 소속 스냅샷을 따른다. 프로필의 이번 주 진행 행도 같은 기준이다
class WeeklyActivityInTeamIntegrationTest extends JudgmentPipelineIntegrationTest {

	@Autowired
	private WeeklyActivityService activityService;
	@Autowired
	private ProfileJudgmentHistoryService profileHistoryService;
	@Autowired
	private TeamLeaveService teamLeaveService;

	@Test
	void 이번_주_화요일에_마지막_팀을_탈퇴해도_이번_주는_판정_대상이다() {
		long teamA = team(outsider());
		Person leaver = settled("leaver", teamA);

		// 이번 주 월~수 잔디, 월요일 기록글 1개
		grassOn(leaver, 1, 0, 1, 2);
		recordOn(leaver, 1, 0);

		clockAt(at(1, 1, 10, 0));
		teamLeaveService.leave(leaver.id(), teamA);
		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(leaver.id(), null, login(leaver));

		// K1: 지금 팀이 0개여도 이번 주 화면 값은 판정 대상 기준 그대로다
		WeeklyActivityResponse activity = thisWeek(leaver);
		assertThat(activity.inTeam()).isTrue();
		assertThat(activity.banner()).isNull();
		assertThat(activity.verifiedDays()).isEqualTo(3);
		assertThat(activity.recordCount()).isEqualTo(1);
		assertThat(activity.passExpected()).isTrue();
		assertThat(activity.requiredVerifiedDays()).isEqualTo(3);
		assertThat(activity.requiredRecordCount()).isEqualTo(1);
		// 지난 주도 내내 소속이었다
		assertThat(weekOf(leaver, 0).inTeam()).isTrue();
		// K2: 프로필 판정 이력에도 이번 주 진행 행이 붙는다
		CursorPage<ProfileJudgmentWeek> page = profileHistoryService.history(leaver.id(), null);
		assertThat(page.items()).hasSize(1);
		ProfileJudgmentWeek inProgress = page.items().get(0);
		assertThat(inProgress.weekStart()).isEqualTo(week(1).toString());
		assertThat(inProgress.result()).isEqualTo(ProfileJudgmentResult.IN_PROGRESS);
		assertThat(inProgress.verifiedDays()).isEqualTo(3);
		assertThat(inProgress.recordCount()).isEqualTo(1);
	}

	@Test
	void 이번_주_화요일에_추방돼_팀이_없어도_진행_중_행과_예상_통과가_나온다() {
		long leaderA = outsider();
		long teamA = team(leaderA);
		Person kicked = settled("kicked", teamA);

		clockAt(at(1, 1, 10, 0));
		teamLeaveService.kick(leaderA, teamA, kicked.id());
		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(kicked.id(), null, login(kicked));

		WeeklyActivityResponse activity = thisWeek(kicked);
		assertThat(activity.inTeam()).isTrue();
		assertThat(activity.banner()).isNull();
		assertThat(activity.verifiedDays()).isZero();
		assertThat(activity.passExpected()).isFalse();
		assertThat(profileHistoryService.history(kicked.id(), null).items())
				.extracting(ProfileJudgmentWeek::result).containsExactly(ProfileJudgmentResult.IN_PROGRESS);
	}

	@Test
	void 지난_주_내내_팀이_없던_회원은_그_주가_판정_대상이_아니다() {
		long teamA = team(outsider());
		Person person = person("noteam", LONG_AGO);
		insertMembership(teamA, person, LONG_AGO, week(0).atStartOfDay());

		clockAt(at(1, 2, 12, 0));

		assertThat(weekOf(person, 0).inTeam()).isFalse();
		assertThat(thisWeek(person).inTeam()).isFalse();
		assertThat(profileHistoryService.history(person.id(), null).items()).isEmpty();
	}

	@Test
	void 이번_주_수요일에_처음_참가한_회원은_판정_대상이고_첫_참가_주_표시는_그대로다() {
		LocalDateTime joinedAt = at(1, 2, 10, 0);
		long teamA = team(outsider());
		Person newcomer = person("newcomer", joinedAt);
		join(newcomer, teamA, joinedAt);

		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(newcomer.id(), null, login(newcomer));

		WeeklyActivityResponse activity = thisWeek(newcomer);
		assertThat(activity.inTeam()).isTrue();
		assertThat(activity.banner()).isEqualTo(ActivityBanner.FIRST_WEEK);
		// 참가 전인 지난 주는 판정 대상이 아니다
		assertThat(weekOf(newcomer, 0).inTeam()).isFalse();
		// 첫 참가 주는 진행 행이 없다
		assertThat(profileHistoryService.history(newcomer.id(), null).items()).isEmpty();
	}

	@Test
	void 판정이_끝난_주는_판정_결과와_어긋나지_않는다() {
		long teamA = team(outsider());
		long teamB = team(outsider());
		// 0주차 일요일에 탈퇴해 0주차는 판정되고, 1주차는 팀 없음으로 제외된다
		Person leaver = settled("leaver", teamA);
		// 0주차 내내 팀이 없다가 1주차에 다른 팀에 들어온다
		Person mover = person("mover", LONG_AGO);
		insertMembership(teamA, mover, LONG_AGO, week(0).atStartOfDay());
		join(mover, teamB, at(1, 1, 10, 0));
		plan(leaver, "--");
		plan(mover, "--");

		clockAt(at(0, 6, 12, 0));
		teamLeaveService.leave(leaver.id(), teamA);
		mondayRun(0);
		mondayRun(1);
		clockAt(at(2, 2, 12, 0));

		assertStatus(leaver, 0, "FAIL");
		assertThat(weekOf(leaver, 0).inTeam()).isTrue();
		assertThat(row(leaver, 1).skipReason()).isEqualTo("NO_TEAM");
		assertThat(weekOf(leaver, 1).inTeam()).isFalse();
		assertThat(row(mover, 0).skipReason()).isEqualTo("NO_TEAM");
		assertThat(weekOf(mover, 0).inTeam()).isFalse();
		assertStatus(mover, 1, "FAIL");
		assertThat(weekOf(mover, 1).inTeam()).isTrue();
	}

	@Test
	void 주_중간에_마지막_팀을_잃고_이번_주_개인_면제가_승인된_회원은_프로필_이번_주_행이_면제다() {
		long leaderA = outsider();
		long teamA = team(leaderA);
		Person leaver = settled("exemptLeaver", teamA);
		approvedPersonalExemption(leaver, leaderA, week(1));

		clockAt(at(1, 1, 10, 0));
		teamLeaveService.leave(leaver.id(), teamA);
		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(leaver.id(), null, login(leaver));

		// 주간 활동과 같은 기준으로 이번 주는 면제다
		assertThat(thisWeek(leaver).banner()).isEqualTo(ActivityBanner.EXEMPTION_WEEK);
		CursorPage<ProfileJudgmentWeek> page = profileHistoryService.history(leaver.id(), null);
		assertThat(page.items()).hasSize(1);
		assertExemptRow(page.items().get(0));
	}

	@Test
	void 이번_주가_면제_기간이면_프로필_이번_주_행이_면제다() {
		long teamA = team(outsider());
		Person member = settled("periodExempt", teamA);
		insertExemptionPeriod(admin(), week(1));
		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(member.id(), null, login(member));

		assertThat(thisWeek(member).banner()).isEqualTo(ActivityBanner.EXEMPTION_WEEK);
		CursorPage<ProfileJudgmentWeek> page = profileHistoryService.history(member.id(), null);
		assertThat(page.items()).hasSize(1);
		assertExemptRow(page.items().get(0));
	}

	@Test
	void 이번_주_개인_면제가_승인_대기면_프로필_이번_주_행은_진행_중이다() {
		long leaderA = outsider();
		long teamA = team(leaderA);
		Person member = settled("pendingExempt", teamA);
		jdbc.update("insert into personal_exemption (member_id, requested_by, week_start, status, reason, created_at)"
				+ " values (?, ?, ?, 'PENDING', '시험 기간', ?)", member.id(), leaderA, week(1), at(1, 0, 9, 0));
		clockAt(at(1, 2, 12, 0));

		assertThat(profileHistoryService.history(member.id(), null).items())
				.extracting(ProfileJudgmentWeek::result).containsExactly(ProfileJudgmentResult.IN_PROGRESS);
	}

	// 면제 행은 인증일 · 기록글 · 제외 사유를 싣지 않는다
	private static void assertExemptRow(ProfileJudgmentWeek row) {
		assertThat(row.weekStart()).isEqualTo(week(1).toString());
		assertThat(row.weekEnd()).isEqualTo(week(1).plusDays(6).toString());
		assertThat(row.result()).isEqualTo(ProfileJudgmentResult.EXEMPT);
		assertThat(row.verifiedDays()).isNull();
		assertThat(row.recordCount()).isNull();
		assertThat(row.skipReason()).isNull();
	}

	private void approvedPersonalExemption(Person person, long requestedBy, LocalDate weekStart) {
		jdbc.update("insert into personal_exemption (member_id, requested_by, week_start, status, reason, responded_at,"
				+ " created_at) values (?, ?, ?, 'APPROVED', '시험 기간', ?, ?)", person.id(), requestedBy, weekStart,
				at(1, 0, 9, 0), at(1, 0, 9, 0));
	}

	private void insertExemptionPeriod(long adminId, LocalDate weekStart) {
		jdbc.update("insert into exemption_period (week_start, reason, created_by, created_at) values (?, ?, ?, ?)",
				weekStart, "방학", adminId, at(0, 0, 9, 0));
	}

	private WeeklyActivityResponse thisWeek(Person person) {
		return activityService.weeklyActivity(person.id(), null);
	}

	private WeeklyActivityResponse weekOf(Person person, int week) {
		return activityService.weeklyActivity(person.id(), week(week).toString());
	}

	private void insertMembership(long teamId, Person person, LocalDateTime joinedAt, LocalDateTime leftAt) {
		jdbc.update("insert into team_member (team_id, member_id, joined_at, left_at, leave_type, joined_by)"
				+ " values (?, ?, ?, ?, ?, 'INVITE_CODE')", teamId, person.id(), joinedAt, leftAt,
				leftAt == null ? null : "SELF");
	}

}
