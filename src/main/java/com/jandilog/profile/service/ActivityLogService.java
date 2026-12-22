package com.jandilog.profile.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.common.validation.InputRules;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.judgment.service.MergedGrass;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ActivityLog;
import com.jandilog.profile.dto.ActivityLogDay;
import com.jandilog.profile.dto.ActivityLogMonth;
import com.jandilog.profile.dto.ActivityPeriod;
import com.jandilog.profile.dto.ProfileGrassStatus;
import com.jandilog.profile.repository.ProfileActivityRepository;

// 활동 내역 그래프 (기능명세서 8장, 2026-12-14 사용자 결정). 하루(KST)마다 기여 수 · 기록글 수 · 댓글 수.
// 올해는 같은 일자별 집계를 달별로 더한다. 조회 횟수는 기간과 상관없이 같다 (2026-12-22 사용자 결정).
// 기여는 2주 캐시와 전체 이력 캐시를 합쳐 쓰고(MergedGrass), 남의 것은 캐시만 읽어 GitHub를 부르지 않는다.
// 본인은 프로필 잔디처럼 전체 이력 캐시가 확실히 없을 때 2주 캐시를 한 번 채우고 오래된 캐시의 자동 갱신을 맡긴다.
// 채움이 GitHub를 기다리므로 트랜잭션을 걸지 않는다. 조회는 회원 1번, 기록글 1번, 댓글 2번, 잔디 상태용 기록글 1번
@Service
public class ActivityLogService {

	private static final Logger log = LoggerFactory.getLogger(ActivityLogService.class);

	private final MemberRepository memberRepository;
	private final JudgmentSourceRepository sourceRepository;
	private final ProfileActivityRepository activityRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService historyCacheService;
	private final GrassViewFillService grassViewFillService;
	private final GrassAutoRefreshService autoRefreshService;
	private final ProfileService profileService;
	private final Clock clock;

	public ActivityLogService(MemberRepository memberRepository, JudgmentSourceRepository sourceRepository,
			ProfileActivityRepository activityRepository, GrassCacheService grassCacheService,
			GrassHistoryCacheService historyCacheService, GrassViewFillService grassViewFillService,
			GrassAutoRefreshService autoRefreshService, ProfileService profileService, Clock clock) {
		this.memberRepository = memberRepository;
		this.sourceRepository = sourceRepository;
		this.activityRepository = activityRepository;
		this.grassCacheService = grassCacheService;
		this.historyCacheService = historyCacheService;
		this.grassViewFillService = grassViewFillService;
		this.autoRefreshService = autoRefreshService;
		this.profileService = profileService;
		this.clock = clock;
	}

	public ActivityLog mine(long memberId, ActivityPeriod period) {
		Member member = memberRepository.findById(memberId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		return build(member, period, true);
	}

	// 남의 프로필용. 없거나 활성이 아닌 회원은 NOT_FOUND (프로필과 같음). 자기 id면 본인 조회와 같다
	public ActivityLog of(long viewerId, String memberId, ActivityPeriod period) {
		Member member = memberRepository.findById(InputRules.id(memberId))
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		return build(member, period, member.getId() == viewerId);
	}

	private ActivityLog build(Member member, ActivityPeriod period, boolean mine) {
		if (period == null) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		long memberId = member.getId();
		LocalDate today = LocalDate.now(clock.withZone(KST));
		LocalDate from = from(period, today);
		LocalDate to = to(period, today);

		Optional<GrassSnapshot> history = readHistory(memberId, mine);
		Optional<GrassSnapshot> twoWeeks = grassCacheService.findLatest(memberId);
		boolean refreshing = mine && autoRefreshService.offerOwn(memberId, twoWeeks);
		MergedGrass grass = MergedGrass.of(twoWeeks, history).orElse(null);
		ProfileService.GrassState state = grassState(member, twoWeeks, history);

		Map<LocalDate, Integer> records = sourceRepository.countRecordPostsByDay(memberId, from, to);
		Map<LocalDate, Integer> comments = activityRepository.countCommentsByDay(memberId, from, to);

		boolean yearly = period == ActivityPeriod.THIS_YEAR;
		List<ActivityLogDay> days = yearly ? List.of() : days(from, to, today, grass, records, comments);
		List<ActivityLogMonth> months = yearly
				? months(from, today, grass, history.map(GrassSnapshot::from).orElse(null), records, comments)
				: List.of();
		return new ActivityLog(period, from.toString(), to.toString(), today.toString(), days, months, state.status(),
				state.contributionsHidden(), grass == null ? null : KstFormats.of(grass.fetchedAt()), refreshing);
	}

	private static List<ActivityLogDay> days(LocalDate from, LocalDate to, LocalDate today, MergedGrass grass,
			Map<LocalDate, Integer> records, Map<LocalDate, Integer> comments) {
		List<ActivityLogDay> days = new ArrayList<>();
		for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
			days.add(new ActivityLogDay(date.toString(), contribution(grass, date, today),
					records.getOrDefault(date, 0), comments.getOrDefault(date, 0)));
		}
		return days;
	}

	// from이 있는 달부터 이번 달까지 달별 합계. 이번 달은 오늘까지 센다.
	// joinedOn: 전체 이력 캐시의 첫 날(GitHub 가입일). 그 앞은 0으로 세고, 캐시가 없으면(null) 모르는 날이다
	private static List<ActivityLogMonth> months(LocalDate from, LocalDate today, MergedGrass grass,
			LocalDate joinedOn, Map<LocalDate, Integer> records, Map<LocalDate, Integer> comments) {
		List<ActivityLogMonth> months = new ArrayList<>();
		LocalDate date = from;
		while (!date.isAfter(today)) {
			YearMonth month = YearMonth.from(date);
			Integer contributions = null;
			int unknownDays = 0;
			int recordCount = 0;
			int commentCount = 0;
			for (; !date.isAfter(today) && YearMonth.from(date).equals(month); date = date.plusDays(1)) {
				Integer count = contribution(grass, date, today);
				if (count == null && joinedOn != null && date.isBefore(joinedOn)) {
					count = 0;
				}
				if (count == null) {
					unknownDays++;
				}
				else {
					contributions = contributions == null ? count : contributions + count;
				}
				recordCount += records.getOrDefault(date, 0);
				commentCount += comments.getOrDefault(date, 0);
			}
			months.add(new ActivityLogMonth(month.toString(), contributions, unknownDays, recordCount, commentCount));
		}
		return months;
	}

	static LocalDate from(ActivityPeriod period, LocalDate today) {
		return switch (period) {
			case THIS_WEEK -> JudgmentWeek.mondayOf(today);
			case THIS_MONTH -> today.withDayOfMonth(1);
			case THIS_YEAR -> today.withDayOfYear(1);
		};
	}

	static LocalDate to(ActivityPeriod period, LocalDate today) {
		return switch (period) {
			case THIS_WEEK -> JudgmentWeek.mondayOf(today).plusDays(6);
			case THIS_MONTH -> today.with(TemporalAdjusters.lastDayOfMonth());
			case THIS_YEAR -> today;
		};
	}

	// 본인은 전체 이력 캐시가 확실히 없을 때(ABSENT) 2주 캐시를 먼저 채운다 (프로필 잔디와 같은 규칙, 한도는 GrassCacheService)
	private Optional<GrassSnapshot> readHistory(long memberId, boolean mine) {
		if (!mine) {
			return historyCacheService.find(memberId);
		}
		GrassHistoryCacheService.Lookup lookup = historyCacheService.lookup(memberId);
		if (lookup.state() == GrassCacheState.ABSENT) {
			grassViewFillService.fillOwn(memberId);
		}
		return Optional.ofNullable(lookup.snapshot());
	}

	// 프로필 grassStatus와 같은 규칙. 읽지 못하면 프로필처럼 NOT_LOADED
	private ProfileService.GrassState grassState(Member member, Optional<GrassSnapshot> twoWeeks,
			Optional<GrassSnapshot> history) {
		try {
			return profileService.grassState(member.getId(), member.getGithubLogin(), twoWeeks, history);
		}
		catch (DataAccessException e) {
			log.warn("활동 내역 잔디 상태를 읽지 못했어요 memberId={} type={}", member.getId(),
					e.getClass().getSimpleName());
			return new ProfileService.GrassState(ProfileGrassStatus.NOT_LOADED, false);
		}
	}

	// 오늘 뒤의 날과 캐시에 없는 날은 null
	private static Integer contribution(MergedGrass grass, LocalDate date, LocalDate today) {
		if (grass == null || date.isAfter(today)) {
			return null;
		}
		GrassDay day = grass.day(date);
		return day == null ? null : day.count();
	}

}
