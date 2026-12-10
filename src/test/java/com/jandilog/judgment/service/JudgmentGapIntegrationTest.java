package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.jandilog.judgment.domain.GrassLookupLimit;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.repository.JudgmentHistoryRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.JudgmentRecordService.Outcome;
import com.jandilog.judgment.service.JudgmentRecordService.Type;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.warning.domain.WarningRecalcResult;
import com.jandilog.warning.service.WarningRecalculationService;

// 판정 구멍 정리 통합 (2026-12-10 결정).
// Q-16: 조회 한도 안의 지난 주 중 그 주에 팀에 속했던 회원의 빠진 판정만 채우고, 확정·보류 행은 건드리지 않는다.
// Q-15: 조회 한도를 넘은 API 오류 보류는 면제(LOOKUP_EXPIRED)로 확정하고 경고를 다시 계산한다.
// Q-S01: 한도 밖 보류는 다시 판정해도 GitHub를 부르지 않고 사유를 바꾸지 않는다.
// Q-S02: 한도 밖 아이디 불일치 보류는 미달로 확정하고 정기 판정의 미달처럼 경고를 만든다(그 주 시작 뒤 추방 반영).
// Q-S03: 빈 판정 채우기는 시작할 때의 오늘로 잔디를 조회해 자정을 넘겨도 한도 끝 주를 판정한다.
// Q-S04: 한도 밖의 빠진 주는 GitHub를 부르지 않고 면제(LOOKUP_EXPIRED)로 기록한다(한 번에 4주).
// 공유 DB의 다른 회원을 판정하지 않도록 빈 판정 대상은 이 테스트가 만든 회원으로 좁히고, 날짜는 먼 미래(2042년)로 잡는다
class JudgmentGapIntegrationTest extends AuthIntegrationTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final LocalDate BASE = JudgmentWeek.mondayOf(LocalDate.of(2042, 3, 3));
	private static final LocalDateTime LONG_AGO = LocalDateTime.of(2040, 1, 1, 9, 0);

	// 실제 클라이언트처럼 조회 구간이 한도(62일)를 넘으면 IllegalArgumentException
	private static final Answer<List<GrassDay>> EVERY_DAY_GRASS = invocation -> {
		LocalDate from = invocation.getArgument(2);
		LocalDate to = invocation.getArgument(3);
		if (ChronoUnit.DAYS.between(from, to) + 1 > GrassLookupLimit.MAX_DAYS) {
			throw new IllegalArgumentException("조회 구간이 한도를 넘어요");
		}
		List<GrassDay> days = new ArrayList<>();
		for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
			days.add(new GrassDay(day, 1));
		}
		return days;
	};

	private record Person(long id, String login, long teamId) {
	}

	@MockitoBean
	private GrassClient grassClient;
	@Autowired
	private MemberJudgmentService memberJudgmentService;
	@Autowired
	private GrassCacheService grassCacheService;
	@Autowired
	private WeeklyJudgmentRepository judgmentRepository;
	@Autowired
	private JudgmentSourceRepository sourceRepository;
	@Autowired
	private JudgmentRecordService recordService;
	@Autowired
	private WarningRecalculationService recalculation;
	@Autowired
	private JudgmentHoldService holdService;

	private final List<Person> people = new ArrayList<>();

	@BeforeEach
	void setUpFakeGrass() {
		doAnswer(EVERY_DAY_GRASS).when(grassClient).fetchDailyContributions(any(), anyString(), any(), any());
	}

	@AfterEach
	void cleanUp() {
		for (Person person : people) {
			long id = person.id();
			jdbc.update("delete from judgment_day where judgment_id in (select id from weekly_judgment where member_id = ?)",
					id);
			jdbc.update("delete from judgment_team where judgment_id in (select id from weekly_judgment where member_id = ?)",
					id);
			jdbc.update("delete from warning_team where warning_id in (select id from warning where member_id = ?)", id);
			jdbc.update("delete from warning where member_id = ?", id);
			jdbc.update("delete from exemption_period where created_by = ?", id);
			jdbc.update("delete from weekly_judgment where member_id = ?", id);
			jdbc.update("delete from post_index where author_id = ?", id);
			jdbc.update("delete from team_member where team_id = ?", person.teamId());
			jdbc.update("delete from team where id = ?", person.teamId());
			Set<String> keys = redis.keys("grass:" + id + ":*");
			if (keys != null && !keys.isEmpty()) {
				redis.delete(keys);
			}
		}
	}

	// ---- Q-16 빈 판정 채우기 ----

	@Test
	void 지난_주_중_판정_행이_빠진_팀원만_채우고_확정_보류_행은_건드리지_않는다() {
		Person full = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		Person held = person(LONG_AGO);
		for (int i = 0; i <= 3; i++) {
			stored(full, week(i), "PASS");
		}
		stored(holes, week(0), "PASS");
		stored(holes, week(3), "PASS");
		posts(holes, week(1), week(2));
		stored(held, week(0), "PASS");
		storedHold(held, week(1), "API_ERROR", 1);
		stored(held, week(2), "FAIL");
		stored(held, week(3), "PASS");
		clockAt(week(4), 8, 0);

		List<LocalDate> filled = gapServiceFor(full, holes, held).fillGaps();

		assertThat(filled).containsExactly(week(1), week(2));
		assertThat(row(holes, week(1))).containsEntry("status", "PASS");
		assertThat(row(holes, week(2))).containsEntry("status", "PASS");
		assertThat(count("weekly_judgment where member_id = ?", full.id())).isEqualTo(4);
		assertThat(row(held, week(1))).containsEntry("status", "HOLD").containsEntry("retry_count", 1);
		assertThat(row(held, week(2))).containsEntry("status", "FAIL");
		verify(grassClient, never()).fetchDailyContributions(any(), eq(full.login()), any(), any());
		verify(grassClient, never()).fetchDailyContributions(any(), eq(held.login()), any(), any());
	}

	@Test
	void 그_주에_하루도_팀에_속하지_않았던_회원의_빈_주는_채우지_않는다() {
		Person anchor = person(LONG_AGO);
		// week(2) 수요일에 참가: week(1)은 소속이 없고 week(2)는 하루라도 소속이다 (Q-04)
		Person late = person(week(2).plusDays(2).atTime(9, 0));
		for (int i = 0; i <= 3; i++) {
			stored(anchor, week(i), "PASS");
		}
		clockAt(week(4), 8, 0);

		gapServiceFor(anchor, late).fillGaps();

		assertThat(row(late, week(1))).isNull();
		assertThat(row(late, week(2))).isNotNull();
		assertThat(row(late, week(3))).isNotNull();
	}

	@Test
	void 조회_한도를_넘은_주는_채우지_않고_한도_안의_주만_채운다() {
		Person anchor = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		for (int i = 0; i <= 9; i++) {
			stored(anchor, week(i), "PASS");
		}
		stored(holes, week(9), "PASS");
		// week(10) 월요일 08:00: 오늘부터 61일 전은 week(1) 수요일이라 한도 안의 첫 주는 week(2)다
		clockAt(week(10), 8, 0);

		List<LocalDate> filled = gapServiceFor(anchor, holes).fillGaps();

		assertThat(filled).containsExactly(week(2), week(3), week(4), week(5), week(6), week(7), week(8));
		assertThat(row(holes, week(0))).isNull();
		assertThat(row(holes, week(1))).isNull();
		for (int i = 2; i <= 8; i++) {
			assertThat(row(holes, week(i))).as("week %d", i).isNotNull();
		}
	}

	@Test
	void 판정할_때가_지나지_않은_직전_주는_채우지_않는다() {
		Person anchor = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		for (int i = 0; i <= 3; i++) {
			stored(anchor, week(i), "PASS");
		}
		// week(4) 월요일 06:59: week(3)은 아직 판정할 때가 아니다
		clockAt(week(4), 6, 59);

		List<LocalDate> filled = gapServiceFor(anchor, holes).fillGaps();

		assertThat(filled).containsExactly(week(0), week(1), week(2));
		assertThat(row(holes, week(3))).isNull();
	}

	// ---- Q-15 한도를 넘은 보류의 면제 확정 ----

	@Test
	void 조회_한도를_넘은_API_오류_보류는_면제로_확정되고_경고_재계산이_다시_돈다() {
		Person member = person(LONG_AGO);
		stored(member, week(0), "PASS");
		storedHold(member, week(1), "API_ERROR", 3);
		stored(member, week(2), "PASS");
		LocalDateTime now = week(1).plusDays(70).atTime(10, 0);
		clockAt(now);
		assertThat(recalculation.calculate(member.id())).isInstanceOf(WarningRecalcResult.OnHold.class);

		int exempted = gapServiceFor(member).settleExpiredHolds();

		assertThat(exempted).isGreaterThanOrEqualTo(1);
		Map<String, Object> row = row(member, week(1));
		assertThat(row).containsEntry("status", "EXEMPT").containsEntry("skip_reason", "LOOKUP_EXPIRED");
		assertThat(row.get("hold_reason")).isNull();
		assertThat(((Timestamp) row.get("judged_at")).toLocalDateTime()).isEqualTo(now);
		assertThat(recalculation.calculate(member.id())).isInstanceOf(WarningRecalcResult.Calculated.class);
	}

	@Test
	void 한도_안의_보류는_사유와_상관없이_그대로_둔다() {
		Person mismatch = person(LONG_AGO);
		Person recent = person(LONG_AGO);
		storedHold(mismatch, week(8), "IDENTITY_MISMATCH", 0);
		storedHold(recent, week(8), "API_ERROR", 3);
		// week(8)은 한도 안
		clockAt(week(9).plusDays(2).atTime(10, 0));

		gapServiceFor(mismatch, recent).settleExpiredHolds();

		assertThat(row(mismatch, week(8))).containsEntry("status", "HOLD").containsEntry("hold_reason",
				"IDENTITY_MISMATCH");
		assertThat(row(recent, week(8))).containsEntry("status", "HOLD").containsEntry("hold_reason", "API_ERROR");
		assertThat(count("warning where member_id = ?", mismatch.id())).isZero();
	}

	@Test
	void 한도가_막_지난_날부터_면제로_확정한다() {
		Person member = person(LONG_AGO);
		storedHold(member, week(0), "API_ERROR", 3);
		// 월요일부터 오늘까지 62일이면 아직 조회할 수 있고, 63일째부터 한도 밖이다
		clockAt(week(0).plusDays(61).atTime(23, 59));
		gapServiceFor(member).settleExpiredHolds();
		assertThat(row(member, week(0))).containsEntry("status", "HOLD");

		clockAt(week(0).plusDays(62).atTime(0, 0));
		gapServiceFor(member).settleExpiredHolds();
		assertThat(row(member, week(0))).containsEntry("status", "EXEMPT");
	}

	@Test
	void 면제로_확정한_주는_다시_판정해도_확정_행이라_건너뛴다() {
		Person member = person(LONG_AGO);
		storedHold(member, week(0), "API_ERROR", 3);
		clockAt(week(0).plusDays(80).atTime(10, 0));
		gapServiceFor(member).settleExpiredHolds();

		memberJudgmentService.judge(member.id(), week(0), true);

		assertThat(row(member, week(0))).containsEntry("status", "EXEMPT").containsEntry("skip_reason",
				"LOOKUP_EXPIRED");
		verify(grassClient, never()).fetchDailyContributions(any(), eq(member.login()), any(), any());
	}

	// ---- Q-S01 한도 밖 보류의 재실행 ----

	@Test
	void 한도_밖_아이디_불일치_보류는_관리자_재시도와_전체_재시도에도_사유가_그대로이고_면제되지_않는다() {
		Person member = person(LONG_AGO);
		storedHold(member, week(0), "IDENTITY_MISMATCH", 0);
		storedHold(member, week(1), "IDENTITY_MISMATCH", 0);
		clockAt(week(12), 10, 0);

		Outcome one = holdService.rerunOne(member.id(), week(0));
		holdService.rerunAll();

		assertThat(one.type()).isEqualTo(Type.SKIPPED_EXPIRED);
		for (LocalDate week : List.of(week(0), week(1))) {
			assertThat(row(member, week)).containsEntry("status", "HOLD").containsEntry("hold_reason",
					"IDENTITY_MISMATCH");
		}
		verify(grassClient, never()).fetchDailyContributions(any(), eq(member.login()), any(), any());

		// 재실행 뒤 정리해도 면제가 아니라 미달이다 (Q-S02)
		gapServiceFor(member).settleExpiredHolds();
		for (LocalDate week : List.of(week(0), week(1))) {
			assertThat(row(member, week)).containsEntry("status", "FAIL");
		}
	}

	@Test
	void 한도_밖_API_오류_보류는_자동_재시도와_관리자_재시도에서_GitHub를_부르지_않고_횟수도_그대로다() {
		Person member = person(LONG_AGO);
		storedHold(member, week(0), "API_ERROR", 1);
		clockAt(week(12), 10, 0);

		Outcome auto = memberJudgmentService.judge(member.id(), week(0), true);
		Outcome manual = holdService.rerunOne(member.id(), week(0));

		assertThat(auto.type()).isEqualTo(Type.SKIPPED_EXPIRED);
		assertThat(manual.type()).isEqualTo(Type.SKIPPED_EXPIRED);
		assertThat(row(member, week(0))).containsEntry("status", "HOLD").containsEntry("hold_reason", "API_ERROR")
				.containsEntry("retry_count", 1);
		verify(grassClient, never()).fetchDailyContributions(any(), eq(member.login()), any(), any());
	}

	// ---- Q-S02 한도 밖 아이디 불일치 보류의 미달 확정 ----

	@Test
	void 한도_밖_아이디_불일치_보류는_미달로_확정되고_스냅샷_팀으로_경고가_생긴다() {
		Person member = person(LONG_AGO);
		stored(member, week(0), "PASS");
		storedHold(member, week(1), "IDENTITY_MISMATCH", 0);
		stored(member, week(2), "PASS");
		LocalDateTime now = week(1).plusDays(70).atTime(10, 0);
		clockAt(now);
		assertThat(recalculation.calculate(member.id())).isInstanceOf(WarningRecalcResult.OnHold.class);

		int settled = gapServiceFor(member).settleExpiredHolds();

		assertThat(settled).isGreaterThanOrEqualTo(1);
		Map<String, Object> judged = jdbc.queryForMap("select id, status, skip_reason, hold_reason, verified_days,"
				+ " record_count, judged_at from weekly_judgment where member_id = ? and week_start = ?", member.id(),
				week(1));
		assertThat(judged).containsEntry("status", "FAIL").containsEntry("skip_reason", null)
				.containsEntry("hold_reason", null).containsEntry("verified_days", null)
				.containsEntry("record_count", null);
		assertThat(((Timestamp) judged.get("judged_at")).toLocalDateTime()).isEqualTo(now);
		assertThat(count("judgment_day where judgment_id = ?", judged.get("id"))).isZero();
		Map<String, Object> warning = jdbc.queryForMap(
				"select id, deleted_at, created_at from warning where member_id = ? and week_start = ?", member.id(),
				week(1));
		assertThat(warning.get("deleted_at")).isNull();
		assertThat(((Timestamp) warning.get("created_at")).toLocalDateTime()).isEqualTo(now);
		assertThat(jdbc.queryForList("select team_id from warning_team where warning_id = ? and removed_at is null",
				Long.class, warning.get("id"))).containsExactly(member.teamId());
		WarningRecalcResult result = recalculation.calculate(member.id());
		assertThat(result).isInstanceOf(WarningRecalcResult.Calculated.class);
		assertThat(((WarningRecalcResult.Calculated) result).warningCount()).isEqualTo(1);
	}

	@Test
	void 미달로_확정할_때_그_주_시작_뒤_추방된_팀은_카테고리에서_빠지고_남는_팀이_없으면_삭제_표시된다() {
		Person member = person(LONG_AGO);
		storedHold(member, week(1), "IDENTITY_MISMATCH", 0);
		LocalDateTime kickedAt = week(3).atTime(12, 0);
		jdbc.update("update team_member set left_at = ?, leave_type = 'KICKED' where member_id = ? and team_id = ?",
				kickedAt, member.id(), member.teamId());
		clockAt(week(1).plusDays(70).atTime(10, 0));

		gapServiceFor(member).settleExpiredHolds();

		assertThat(row(member, week(1))).containsEntry("status", "FAIL");
		Map<String, Object> warning = jdbc.queryForMap(
				"select id, deleted_at, delete_reason from warning where member_id = ? and week_start = ?", member.id(),
				week(1));
		assertThat(warning).containsEntry("delete_reason", "KICKED");
		assertThat(((Timestamp) warning.get("deleted_at")).toLocalDateTime()).isEqualTo(kickedAt);
		assertThat(jdbc.queryForObject("select removed_at from warning_team where warning_id = ?", Timestamp.class,
				warning.get("id")).toLocalDateTime()).isEqualTo(kickedAt);
	}

	@Test
	void 그_주에_면제_기간이_있으면_한도_밖_보류를_사유와_상관없이_그_면제로_확정한다() {
		Person member = person(LONG_AGO);
		Person apiError = person(LONG_AGO);
		storedHold(member, week(1), "IDENTITY_MISMATCH", 0);
		storedHold(apiError, week(1), "API_ERROR", 3);
		jdbc.update("insert into exemption_period (week_start, reason, created_by, created_at) values (?, ?, ?, ?)",
				week(1), "구멍 시험", member.id(), week(1).atTime(9, 0));
		clockAt(week(1).plusDays(70).atTime(10, 0));

		gapServiceFor(member, apiError).settleExpiredHolds();

		assertThat(row(member, week(1))).containsEntry("status", "EXEMPT").containsEntry("skip_reason",
				"EXEMPTION_PERIOD");
		assertThat(row(apiError, week(1))).containsEntry("status", "EXEMPT").containsEntry("skip_reason",
				"EXEMPTION_PERIOD");
		assertThat(count("warning where member_id = ?", member.id())).isZero();
	}

	// ---- Q-S03 빈 판정 채우기와 잔디 조회의 같은 오늘 ----

	@Test
	void 빈_판정_채우기가_자정을_넘겨도_시작할_때의_오늘로_조회해_한도_끝_주를_판정한다() {
		Person anchor = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		for (int i = 0; i <= 8; i++) {
			stored(anchor, week(i), "PASS");
		}
		stored(holes, week(8), "PASS");
		posts(holes, week(1));
		// week(9) 토요일 23:59: 오늘부터 61일 전이 week(1) 월요일이라 week(1)의 조회 구간이 꼭 62일이다
		LocalDateTime saturday = week(9).plusDays(5).atTime(23, 59);
		assertThat(GrassLookupLimit.earliestDay(saturday.toLocalDate())).isEqualTo(week(1));
		clockAt(saturday);

		// 첫 주의 대상을 읽은 뒤 자정을 넘긴다
		List<LocalDate> filled = gapServiceFor(() -> clockAt(saturday.plusMinutes(2)), anchor, holes).fillGaps();

		assertThat(filled).first().isEqualTo(week(1));
		assertThat(row(holes, week(1))).containsEntry("status", "PASS");
	}

	// ---- Q-S04 한도 밖 빈 주 기록 ----

	@Test
	void 한도_밖의_빠진_주는_GitHub를_부르지_않고_면제로_기록하고_한도_안의_주는_건드리지_않는다() {
		Person anchor = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		// week(2) 수요일에 처음 참가: week(0)·week(1)은 소속이 없고 week(2)는 첫 참가 주다
		Person late = person(week(2).plusDays(2).atTime(9, 0));
		for (int i = 0; i <= 9; i++) {
			stored(anchor, week(i), "PASS");
		}
		stored(holes, week(9), "PASS");
		// week(12) 월요일: 한도 안의 첫 주는 week(4)라 week(0)~week(3)이 한도 밖이다
		clockAt(week(12), 8, 0);

		List<LocalDate> recorded = gapServiceFor(anchor, holes, late).recordExpiredGaps();

		assertThat(recorded).containsExactly(week(0), week(1), week(2), week(3));
		for (int i = 0; i <= 3; i++) {
			assertThat(row(holes, week(i))).as("week %d", i).containsEntry("status", "EXEMPT")
					.containsEntry("skip_reason", "LOOKUP_EXPIRED");
		}
		assertThat(row(holes, week(4))).isNull();
		assertThat(row(late, week(1))).isNull();
		assertThat(row(late, week(2))).containsEntry("status", "EXCLUDED").containsEntry("skip_reason", "FIRST_WEEK");
		assertThat(row(late, week(3))).containsEntry("status", "EXEMPT").containsEntry("skip_reason", "LOOKUP_EXPIRED");
		assertThat(count("warning where member_id in (?, ?)", holes.id(), late.id())).isZero();
		verify(grassClient, never()).fetchDailyContributions(any(), anyString(), any(), any());
	}

	@Test
	void 한도_밖_빈_주는_한_번에_4주까지_기록하고_다음_실행이_이어서_기록한다() {
		Person anchor = person(LONG_AGO);
		Person holes = person(LONG_AGO);
		for (int i = 0; i <= 15; i++) {
			stored(anchor, week(i), "PASS");
		}
		stored(holes, week(15), "PASS");
		// week(16) 월요일: 한도 안의 첫 주는 week(8)이라 week(0)~week(7)이 한도 밖이다
		clockAt(week(16), 8, 0);

		assertThat(gapServiceFor(anchor, holes).recordExpiredGaps()).containsExactly(week(0), week(1), week(2),
				week(3));
		assertThat(row(holes, week(4))).isNull();
		assertThat(gapServiceFor(anchor, holes).recordExpiredGaps()).containsExactly(week(4), week(5), week(6),
				week(7));
		assertThat(gapServiceFor(anchor, holes).recordExpiredGaps()).isEmpty();
	}

	@Test
	void 행이_없는_한도_밖_주를_판정하면_보류를_거치지_않고_면제로_저장한다() {
		Person member = person(LONG_AGO);
		clockAt(week(12), 10, 0);

		Outcome outcome = memberJudgmentService.judge(member.id(), week(0));

		assertThat(outcome.type()).isEqualTo(Type.CREATED);
		assertThat(row(member, week(0))).containsEntry("status", "EXEMPT").containsEntry("skip_reason",
				"LOOKUP_EXPIRED");
		verify(grassClient, never()).fetchDailyContributions(any(), eq(member.login()), any(), any());
	}

	// ---- 도우미 ----

	private static LocalDate week(int offset) {
		return BASE.plusWeeks(offset);
	}

	private void clockAt(LocalDate date, int hour, int minute) {
		clockAt(date.atTime(hour, minute));
	}

	private void clockAt(LocalDateTime kst) {
		clock.fixAt(kst.atZone(KST).toInstant());
	}

	private Person person(LocalDateTime teamJoinedAt) {
		long id = members.active();
		String login = jdbc.queryForObject("select github_login from member where id = ?", String.class, id);
		jdbc.update("update member set first_team_joined_at = ? where id = ?", teamJoinedAt, id);
		jdbc.update("insert into team (name, leader_id, invite_code, is_public, created_at) values (?, ?, ?, true, ?)",
				"구멍-" + members.tag(), id, "GP" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
						.toUpperCase(), teamJoinedAt);
		long teamId = jdbc.queryForObject("select max(id) from team where leader_id = ?", Long.class, id);
		jdbc.update("insert into team_member (team_id, member_id, joined_at, joined_by) values (?, ?, ?, 'INVITE_CODE')",
				teamId, id, teamJoinedAt);
		Person person = new Person(id, login, teamId);
		people.add(person);
		return person;
	}

	private void stored(Person person, LocalDate week, String status) {
		jdbc.update("insert into weekly_judgment (member_id, week_start, status, retry_count, verified_days,"
				+ " record_count, corrected, judged_at) values (?, ?, ?, 0, 3, 1, false, ?)", person.id(), week, status,
				week.plusWeeks(1).atTime(7, 0));
		long judgmentId = jdbc.queryForObject(
				"select id from weekly_judgment where member_id = ? and week_start = ?", Long.class, person.id(), week);
		jdbc.update("insert into judgment_team (judgment_id, team_id) values (?, ?)", judgmentId, person.teamId());
	}

	private void storedHold(Person person, LocalDate week, String reason, int retryCount) {
		jdbc.update("insert into weekly_judgment (member_id, week_start, status, hold_reason, retry_count, corrected)"
				+ " values (?, ?, 'HOLD', ?, ?, false)", person.id(), week, reason, retryCount);
		long judgmentId = jdbc.queryForObject(
				"select id from weekly_judgment where member_id = ? and week_start = ?", Long.class, person.id(), week);
		jdbc.update("insert into judgment_team (judgment_id, team_id) values (?, ?)", judgmentId, person.teamId());
	}

	private void posts(Person person, LocalDate... weeks) {
		for (LocalDate week : weeks) {
			LocalDate day = week.plusDays(2);
			jdbc.update("insert into post_index (mongo_post_id, author_id, post_type, is_record, written_date, created_at)"
					+ " values (?, ?, 'DEVLOG', true, ?, ?)", UUID.randomUUID().toString().replace("-", "").substring(0, 24),
					person.id(), day, day.atTime(12, 0));
		}
	}

	private Map<String, Object> row(Person person, LocalDate week) {
		List<Map<String, Object>> rows = jdbc.queryForList(
				"select status, skip_reason, hold_reason, retry_count, judged_at from weekly_judgment"
						+ " where member_id = ? and week_start = ?", person.id(), week);
		return rows.isEmpty() ? null : rows.get(0);
	}

	private JudgmentGapService gapServiceFor(Person... targets) {
		return gapServiceFor(() -> {
		}, targets);
	}

	// 빈 판정 대상을 넘겨 준 사람들로 좁힌 서비스. 판정 이력의 가장 이른·최근 주도 그 사람들의 행으로 좁히고 나머지는 실제 빈을 쓴다.
	// afterFirstTargets: 첫 주의 대상을 읽은 직후 한 번 부른다(시계 넘기기용)
	private JudgmentGapService gapServiceFor(Runnable afterFirstTargets, Person... targets) {
		Set<Long> ids = new java.util.HashSet<>();
		for (Person target : targets) {
			ids.add(target.id());
		}
		String in = ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
		Optional<LocalDate> earliest = Optional.ofNullable(jdbc.queryForObject(
				"select min(week_start) from weekly_judgment where member_id in (" + in + ")", LocalDate.class));
		Optional<LocalDate> latest = Optional.ofNullable(jdbc.queryForObject(
				"select max(week_start) from weekly_judgment where member_id in (" + in + ")", LocalDate.class));
		WeeklyJudgmentRepository scoped = mock(WeeklyJudgmentRepository.class, delegatesTo(judgmentRepository));
		doReturn(earliest).when(scoped).findEarliestWeekStart();
		JudgmentHistoryRepository history = () -> latest;
		JudgmentSourceRepository real = sourceRepository;
		java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
		JudgmentSourceRepository onlyTargets = new JudgmentSourceRepository() {
			@Override
			public List<MemberRef> findTeamMembersWithoutJudgment(LocalDate weekStart) {
				List<MemberRef> found = real.findTeamMembersWithoutJudgment(weekStart).stream()
						.filter(m -> ids.contains(m.id())).toList();
				if (first.getAndSet(false)) {
					afterFirstTargets.run();
				}
				return found;
			}
		};
		WeeklyJudgmentBatchService batch = new WeeklyJudgmentBatchService(onlyTargets, judgmentRepository,
				memberJudgmentService, grassCacheService, clock);
		return new JudgmentGapService(batch, history, scoped, recordService, clock);
	}

	private int count(String fromWhere, Object... args) {
		Integer count = jdbc.queryForObject("select count(*) from " + fromWhere, Integer.class, args);
		return count == null ? 0 : count;
	}

}
