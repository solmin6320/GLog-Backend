package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.validation.InputDateRange;
import com.jandilog.judgment.domain.JudgmentCalculator;
import com.jandilog.judgment.domain.JudgmentDay;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.ActivityBanner;
import com.jandilog.judgment.dto.ActivityDayResponse;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.dto.JudgmentHistoryItem;
import com.jandilog.judgment.dto.WeekJudgmentResponse;
import com.jandilog.judgment.dto.WeeklyActivityResponse;
import com.jandilog.judgment.repository.JudgmentDayRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;

// 본인 주간 활동 조회 (CM-01 이번 주 진행, AC-01). 잔디는 캐시만 읽고 GitHub를 부르지 않는다(기능명세서 5장).
// 오래된 캐시의 자동 갱신은 GrassAutoRefreshService가 뒤에서 한다.
// 캐시가 없을 때의 채움은 리졸버가 이 트랜잭션 밖에서 먼저 한다(GrassViewFillService).
// 기록글 수는 실시간(post_index), 인증일·잔디는 캐시를 갱신한 시점 값이다 (화면설계서 5-2-6).
// 2주 캐시가 덮지 못하는 지난 주는 전체 이력 캐시로 채운다 (2026-12-14 사용자 결정).
// 판정이 끝난 주는 판정 시점에 저장한 judgment_day를 보여준다
@Service
public class WeeklyActivityService {

	static final int PAGE_SIZE = CursorCodec.PAGE_SIZE;
	// 첫 페이지의 커서 상한. PostgreSQL DATE 범위 안의 먼 미래
	private static final LocalDate CURSOR_START = LocalDate.of(9999, 12, 31);

	private final MemberRepository memberRepository;
	private final WeeklyJudgmentRepository judgmentRepository;
	private final JudgmentDayRepository dayRepository;
	private final JudgmentSourceRepository sourceRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassAutoRefreshService autoRefreshService;
	private final Clock clock;

	public WeeklyActivityService(MemberRepository memberRepository, WeeklyJudgmentRepository judgmentRepository,
			JudgmentDayRepository dayRepository, JudgmentSourceRepository sourceRepository,
			GrassCacheService grassCacheService, GrassHistoryCacheService historyCacheService,
			GrassAutoRefreshService autoRefreshService, Clock clock) {
		this.memberRepository = memberRepository;
		this.judgmentRepository = judgmentRepository;
		this.dayRepository = dayRepository;
		this.sourceRepository = sourceRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.autoRefreshService = autoRefreshService;
		this.clock = clock;
	}

	// 본인이 자기 주간 활동을 볼 때. 본인 자동 갱신 기준을 쓰고 갱신 중 표시를 낸다 (2026-12-22 사용자 결정)
	@Transactional(readOnly = true)
	public WeeklyActivityResponse myWeeklyActivity(long memberId, String weekStartText) {
		return activity(memberId, weekStartText, true);
	}

	// 프로필 판정 이력용. 누가 보는지 가리지 않아 자동 갱신 기준은 1시간이고 갱신 중 표시는 늘 false다
	@Transactional(readOnly = true)
	public WeeklyActivityResponse weeklyActivity(long memberId, String weekStartText) {
		return activity(memberId, weekStartText, false);
	}

	// weekStart: 월요일 날짜 문자열, 비우면 이번 주. 미래 주는 볼 것이 없어 INVALID_INPUT
	private WeeklyActivityResponse activity(long memberId, String weekStartText, boolean mine) {
		LocalDate thisWeek = JudgmentWeek.thisMonday(clock);
		LocalDate weekStart = parseWeekStart(weekStartText, thisWeek);

		Member member = memberRepository.findById(memberId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		WeeklyJudgment judgment = judgmentRepository.findByMemberIdAndWeekStart(memberId, weekStart).orElse(null);
		Week week = new Week(memberId, member, weekStart, weekStart.equals(thisWeek),
				judgedWeek(memberId, weekStart, judgment), judgment, mine);

		List<JudgmentDay> storedDays = storedDays(judgment);
		return storedDays.size() == 7 ? storedWeek(week, storedDays) : liveWeek(week);
	}

	// 판정 대상 주인가. 판정 행이 있으면 판정에 쓴 소속 스냅샷, 없으면 그 주(이번 주는 지금까지)에 하루라도 소속이었는가 (Q-04, 2026-12-09 변경)
	private boolean judgedWeek(long memberId, LocalDate weekStart, WeeklyJudgment judgment) {
		return judgment != null ? sourceRepository.hasJudgmentTeam(judgment.getId())
				: !sourceRepository.findTeamIdsDuringWeek(memberId, weekStart).isEmpty();
	}

	// 판정 시점 값은 통과·미달 주에만 쓴다. 정정·소급 면제로 면제가 된 주는 예전 수치가 남아 있어도 새로 계산해 보여준다
	private List<JudgmentDay> storedDays(WeeklyJudgment judgment) {
		return judgment != null && judgment.getStatus().showsCounts()
				? dayRepository.findByJudgmentIdOrderByDay(judgment.getId())
				: List.of();
	}

	// 판정 시점에 저장한 값. 잔디 캐시는 이미 사라졌다
	private WeeklyActivityResponse storedWeek(Week week, List<JudgmentDay> storedDays) {
		List<ActivityDayResponse> days = storedDays.stream()
				.map(d -> new ActivityDayResponse(d.getDay().toString(), d.isHasGrass(), null, d.isHasRecord(), null))
				.toList();
		WeeklyJudgment judgment = week.judgment();
		return new WeeklyActivityResponse(week.weekStart().toString(), week.weekEnd().toString(), week.currentWeek(),
				week.inTeam(), days, judgment.getVerifiedDays(),
				judgment.getRecordCount() == null ? 0 : judgment.getRecordCount(),
				JudgmentCalculator.REQUIRED_VERIFIED_DAYS, JudgmentCalculator.REQUIRED_RECORD_COUNT, null, true, null,
				null, WeekJudgmentResponse.from(judgment),
				week.mine() && autoRefreshService.isPending(week.memberId()));
	}

	// 저장된 값이 없는 주: 기록글 수는 실시간, 인증일·잔디는 캐시로 계산한다
	private WeeklyActivityResponse liveWeek(Week week) {
		Map<LocalDate, Integer> posts = sourceRepository.countRecordPostsByDay(week.memberId(), week.weekStart(),
				week.weekEnd());
		Optional<GrassSnapshot> latest = grassCacheService.findLatest(week.memberId());
		boolean refreshing = offerRefresh(week, latest);
		WeekGrass grass = grassOfWeek(week, latest);
		MergedGrass merged = grass == null ? null : grass.merged();
		WeekTally tally = tally(week.weekStart(), posts, merged);

		// 잔디를 못 불러왔으면 인증일을 알 수 없다 (E-32)
		Integer verifiedDays = merged == null ? null : tally.verified();
		Boolean passExpected = week.currentWeek() && verifiedDays != null
				? verifiedDays >= JudgmentCalculator.REQUIRED_VERIFIED_DAYS
						&& tally.recordCount() >= JudgmentCalculator.REQUIRED_RECORD_COUNT
				: null;
		ActivityBanner banner = week.currentWeek()
				? banner(week.member(), week.weekStart(), grass == null ? null : grass.recent(), tally.recordCount())
				: null;

		return new WeeklyActivityResponse(week.weekStart().toString(), week.weekEnd().toString(), week.currentWeek(),
				week.inTeam(), tally.days(), verifiedDays, tally.recordCount(),
				JudgmentCalculator.REQUIRED_VERIFIED_DAYS, JudgmentCalculator.REQUIRED_RECORD_COUNT, passExpected,
				merged != null,
				merged == null ? null : DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(merged.fetchedAt()), banner,
				week.judgment() == null ? null : WeekJudgmentResponse.from(week.judgment()), refreshing);
	}

	// 읽은 2주 캐시가 오래됐으면(본인 2분, 그 밖 1시간) 뒤에서 갱신을 맡긴다. 응답은 지금 캐시다.
	// 본인이 볼 때만 갱신 중 여부를 돌려준다
	private boolean offerRefresh(Week week, Optional<GrassSnapshot> latest) {
		if (week.mine()) {
			return autoRefreshService.offerOwn(week.memberId(), latest);
		}
		autoRefreshService.offer(week.memberId(), latest);
		return false;
	}

	// 2주 캐시는 지난 주 월요일부터 덮는다. 이번 주와 2주 캐시가 덮는 주는 2주 캐시만 쓴다.
	// 덮지 못하는 지난 주는 전체 이력 캐시와 합쳐 7일이 모두 있을 때만 쓰고, 아니면 알 수 없는 것으로 본다 (0칸으로 오해하지 않게).
	private WeekGrass grassOfWeek(Week week, Optional<GrassSnapshot> latest) {
		Optional<GrassSnapshot> covering = latest.filter(s -> !s.from().isAfter(week.weekStart()));
		if (covering.isPresent() || week.currentWeek()) {
			return MergedGrass.of(covering, Optional.empty())
					.map(merged -> new WeekGrass(covering.get(), merged))
					.orElse(null);
		}
		return MergedGrass.of(latest, historyCacheService.find(week.memberId()))
				.filter(merged -> merged.covers(week.weekStart(), week.weekEnd()))
				.map(merged -> new WeekGrass(null, merged))
				.orElse(null);
	}

	// recent는 그 주를 덮는 2주 캐시(배너 E-39 기준), 전체 이력으로 채운 지난 주면 null
	private record WeekGrass(GrassSnapshot recent, MergedGrass merged) {
	}

	// 월~일 7일의 일자별 응답과 기록글 수·인증일 수. 잔디가 있거나 기록글이 있으면 인증일이다
	private static WeekTally tally(LocalDate weekStart, Map<LocalDate, Integer> posts, MergedGrass merged) {
		List<ActivityDayResponse> days = new ArrayList<>(7);
		int recordCount = 0;
		int verified = 0;
		for (int i = 0; i < 7; i++) {
			LocalDate date = weekStart.plusDays(i);
			GrassDay grass = merged == null ? null : merged.day(date);
			int posted = posts.getOrDefault(date, 0);
			recordCount += posted;
			if ((grass != null && grass.hasGrass()) || posted > 0) {
				verified++;
			}
			days.add(new ActivityDayResponse(date.toString(), grass == null ? null : grass.hasGrass(),
					grass == null ? null : grass.count(), posted > 0, posted));
		}
		return new WeekTally(days, recordCount, verified);
	}

	// 조회 대상 주와 그 주를 보여주는 데 쓰는 값 묶음. judgment는 판정 전이면 null, mine은 본인 조회
	private record Week(long memberId, Member member, LocalDate weekStart, boolean currentWeek, boolean inTeam,
			WeeklyJudgment judgment, boolean mine) {

		LocalDate weekEnd() {
			return weekStart.plusDays(6);
		}
	}

	private record WeekTally(List<ActivityDayResponse> days, int recordCount, int verified) {
	}

	// 지난 판정 목록: 최근 주부터 커서 기반 20개. 커서는 마지막 행 주차를 감싼 불투명 문자열 (Q-06)
	@Transactional(readOnly = true)
	public CursorPage<JudgmentHistoryItem> history(long memberId, String cursor) {
		LocalDate before = decodeCursor(cursor);
		List<WeeklyJudgment> rows = judgmentRepository.findByMemberIdAndWeekStartLessThanOrderByWeekStartDesc(memberId,
				before, PageRequest.of(0, PAGE_SIZE + 1));
		PageSlice<WeeklyJudgment> page = PageSlice.of(rows, last -> encodeCursor(last.getWeekStart()));
		// 제외·면제·보류 주는 인증일·기록글을 "—"(null)로 둔다. 저장된 값은 지우지 않아 통과·미달로 되돌리면 다시 보인다
		List<JudgmentHistoryItem> items = page.rows().stream()
				.map(j -> new JudgmentHistoryItem(j.getWeekStart().toString(), j.getWeekStart().plusDays(6).toString(),
						j.getStatus(), j.getSkipReason(), j.getHoldReason(),
						j.getStatus().showsCounts() ? j.getVerifiedDays() : null,
						j.getStatus().showsCounts() ? j.getRecordCount() : null, j.isCorrected()))
				.toList();
		return new CursorPage<>(items, page.nextCursor());
	}

	// 배너는 하나만: 이용 정지 주(판정 제외 SUSPENDED와 같은 기준) → E-39 → E-32 → E-36 → E-46 순 (CM-01 ⑥)
	private ActivityBanner banner(Member member, LocalDate weekStart, GrassSnapshot snapshot, int recordCount) {
		if (sourceRepository.wasSuspendedDuringWeek(member.getId(), weekStart)) {
			return ActivityBanner.SUSPENDED_WEEK;
		}
		if (snapshot != null && snapshot.totalContributions() == 0 && recordCount > 0) {
			return ActivityBanner.CONTRIBUTIONS_HIDDEN;
		}
		if (snapshot == null) {
			return ActivityBanner.GRASS_NOT_LOADED;
		}
		if (member.getFirstTeamJoinedAt() != null
				&& JudgmentWeek.mondayOf(member.getFirstTeamJoinedAt().toLocalDate()).equals(weekStart)) {
			return ActivityBanner.FIRST_WEEK;
		}
		if (sourceRepository.isExemptionPeriod(weekStart)
				|| sourceRepository.hasApprovedPersonalExemption(member.getId(), weekStart)) {
			return ActivityBanner.EXEMPTION_WEEK;
		}
		return null;
	}

	private static LocalDate parseWeekStart(String text, LocalDate thisWeek) {
		if (text == null || text.isBlank()) {
			return thisWeek;
		}
		try {
			LocalDate weekStart = LocalDate.parse(text.strip());
			if (JudgmentWeek.isMonday(weekStart) && !weekStart.isAfter(thisWeek)) {
				return InputDateRange.check(weekStart);
			}
		}
		catch (DateTimeParseException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	static String encodeCursor(LocalDate lastWeekStart) {
		return CursorCodec.encode(lastWeekStart.toString());
	}

	// 커서가 없으면 첫 페이지, 형식이 틀리면 잘못된 입력
	static LocalDate decodeCursor(String cursor) {
		return CursorCodec.decodeDate(cursor, CURSOR_START);
	}

}
