package com.jandilog.judgment.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.dto.ActivityBanner;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.WeeklyActivityService;
import com.jandilog.testsupport.judgment.JudgmentFixture.JudgmentRow;
import com.jandilog.testsupport.judgment.JudgmentPipelineIntegrationTest;

// 이용 정지 주의 판정 제외: 그 주(월 00:00~일 23:59:59)에 하루라도 정지 상태였으면 제외(SUSPENDED)이고,
// 정지 전에 확정된 판정은 바꾸지 않는다 (기능명세서 9장 '회원 관리', 2026-12-14)
class JudgmentSuspensionIntegrationTest extends JudgmentPipelineIntegrationTest {

	@Autowired
	private JudgmentSourceRepository sourceRepository;
	@Autowired
	private WeeklyActivityService activityService;

	private long suspender;

	@AfterEach
	void deleteSuspensions() {
		jdbc.update("delete from member_suspension where suspended_by = ?", suspender);
	}

	// 정지·해제한 관리자. 테스트마다 한 명
	private long suspender() {
		if (suspender == 0) {
			suspender = admin();
		}
		return suspender;
	}

	// 정지 이력 한 행. releasedAt이 null이면 지금도 정지 중이라 회원 상태도 SUSPENDED로 둔다
	private void suspension(Person person, LocalDateTime suspendedAt, LocalDateTime releasedAt) {
		long by = suspender();
		jdbc.update("insert into member_suspension (member_id, suspended_at, suspended_by, reason, released_at, released_by)"
				+ " values (?, ?, ?, '시험 정지', ?, ?)", person.id(), suspendedAt, by, releasedAt,
				releasedAt == null ? null : by);
		jdbc.update("update member set status = ? where id = ?", releasedAt == null ? "SUSPENDED" : "ACTIVE",
				person.id());
	}

	private void assertSuspendedWeek(Person person, int week) {
		JudgmentRow row = row(person, week);
		assertThat(row.status()).as("%s %d주차", person, week).isEqualTo("EXCLUDED");
		assertThat(row.skipReason()).as("%s %d주차 사유", person, week).isEqualTo("SUSPENDED");
		assertThat(row.verifiedDays()).isNull();
		assertThat(fixture.days(row.id())).isEmpty();
	}

	@Test
	void 주_중간에_정지되면_그_주부터_제외되고_정지_전에_판정된_주와_경고는_그대로다() {
		long team = team(outsider());
		Person person = settled("mid", team);
		plan(person, "-PG");
		mondayRun(0);
		JudgmentRow before = row(person, 0);
		assertStatus(person, 0, "FAIL");

		suspension(person, at(1, 2, 10, 0), null);
		mondayRun(1);
		mondayRun(2);

		assertThat(row(person, 0)).isEqualTo(before);
		assertSuspendedWeek(person, 1);
		assertSuspendedWeek(person, 2);
		assertThat(aliveWarningWeeks(person)).containsExactly(week(0));
		assertState("w2", person, 1, 0);
	}

	@Test
	void 주_중간에_풀려도_그_주는_제외이고_다음_주부터_다시_판정된다() {
		long team = team(outsider());
		Person person = settled("released", team);
		plan(person, "--P-");
		suspension(person, at(0, 0, 0, 0).minusDays(3), at(1, 3, 9, 0));

		mondayRuns(0, 3);

		assertSuspendedWeek(person, 0);
		assertSuspendedWeek(person, 1);
		assertStatus(person, 2, "PASS");
		assertStatus(person, 3, "FAIL");
		assertThat(aliveWarningWeeks(person)).containsExactly(week(3));
	}

	@Test
	void 주_경계에_정확히_정지되거나_풀린_주는_정지된_주로_보지_않는다() {
		long team = team(outsider());
		Person person = settled("edge", team);
		plan(person, "P-P");
		// 0주차가 끝나는 순간(1주차 월 00:00) 정지, 2주차가 시작되는 순간 해제
		suspension(person, week(1).atStartOfDay(), week(2).atStartOfDay());

		mondayRuns(0, 2);

		assertStatus(person, 0, "PASS");
		assertSuspendedWeek(person, 1);
		assertStatus(person, 2, "PASS");
	}

	@Test
	void 일요일_23시59분에_잠깐_정지됐다_풀려도_그_주는_제외다() {
		long team = team(outsider());
		Person person = settled("short", team);
		plan(person, "-");
		suspension(person, at(0, 6, 23, 59), at(0, 6, 23, 59).plusSeconds(30));

		mondayRun(0);

		assertSuspendedWeek(person, 0);
		assertThat(aliveWarningWeeks(person)).isEmpty();
	}

	@Test
	void 정지_전_주의_보류는_정지된_뒤_재시도에서도_정상_판정된다() {
		long team = team(outsider());
		Person person = settled("hold", team);
		plan(person, "-");
		grass.failFor(login(person), HoldReason.API_ERROR);
		mondayRun(0);
		assertStatus(person, 0, "HOLD");

		suspension(person, at(1, 0, 7, 5), null);
		grass.recover(login(person));
		retryTick(0, 10);

		assertStatus(person, 0, "FAIL");
		assertThat(row(person, 0).skipReason()).isNull();
		assertThat(aliveWarningWeeks(person)).containsExactly(week(0));
	}

	@Test
	void 팀이_없는_정지_회원은_팀_없음으로_남는다() {
		Person person = person("noteam", LONG_AGO);
		suspension(person, at(0, 1, 9, 0), null);

		mondayRun(0);

		assertThat(row(person, 0).skipReason()).isEqualTo("NO_TEAM");
	}

	@Test
	void 이번_주에_정지됐다_풀린_회원은_정지_주_배너가_나오고_지난_주에만_정지였으면_나오지_않는다() {
		long team = team(outsider());
		Person thisWeek = settled("banner-now", team);
		Person lastWeek = settled("banner-old", team);
		suspension(thisWeek, at(1, 0, 9, 0), at(1, 1, 9, 0));
		// 이번 주가 시작되는 순간 해제
		suspension(lastWeek, at(0, 2, 9, 0), week(1).atStartOfDay());
		clockAt(at(1, 2, 12, 0));
		grassCacheService.getOrFetch(thisWeek.id(), null, login(thisWeek));
		grassCacheService.getOrFetch(lastWeek.id(), null, login(lastWeek));

		assertThat(activityService.weeklyActivity(thisWeek.id(), null).banner())
				.isEqualTo(ActivityBanner.SUSPENDED_WEEK);
		assertThat(activityService.weeklyActivity(lastWeek.id(), null).banner()).isNull();
	}

	@Test
	void 빈_판정_채우기_대상에는_정지_회원도_들고_잔디_갱신_대상에는_빠진다() {
		long team = team(outsider());
		Person suspended = settled("gap", team);
		Person active = settled("gap-active", team);
		suspension(suspended, at(0, 2, 9, 0), null);

		List<Long> gapTargets = sourceRepository.findTeamMembersWithoutJudgment(week(0)).stream()
				.map(MemberRef::id).toList();
		List<Long> activeTargets = sourceRepository.findActiveMembers().stream().map(MemberRef::id).toList();

		assertThat(gapTargets).contains(suspended.id(), active.id());
		assertThat(activeTargets).contains(active.id()).doesNotContain(suspended.id());
		assertThat(sourceRepository.findSuspendedDuringWeek(List.of(suspended.id(), active.id()), week(0)))
				.containsExactly(suspended.id());
		assertThat(sourceRepository.findSuspendedDuringWeek(List.of(suspended.id()), week(-1))).isEmpty();
	}

}
