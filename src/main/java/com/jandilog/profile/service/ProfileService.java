package com.jandilog.profile.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.dto.GrassDay;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchFailures;
import com.jandilog.judgment.service.GrassHistoryCacheService;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileGrass;
import com.jandilog.profile.dto.ProfileGrassStatus;
import com.jandilog.profile.dto.ProfileTeam;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.dto.ProfileWarning;
import com.jandilog.profile.repository.ProfileActivityRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.warning.service.WarningRecalculationService;

// 프로필 조회 (기능명세서 8장, PR-01). 본인 · 타인이 같은 모양이고 활성 회원만 볼 수 있다.
// 잔디는 캐시를 그대로 보여주고 오래됐으면 뒤에서 갱신을 맡긴다 (본인 2분, 남의 것 1시간, 기능명세서 5장). 본인 프로필에서 두 캐시가 모두 없을 때만
// 판정용 2주 캐시를 GitHub에서 한 번 채운다 (2026-12-05 PM 결정 D-a·D-b). 이 클래스는 트랜잭션을 걸지 않는다(D-e).
// GitHub 가입일부터의 전체 이력 캐시를 먼저 쓰고, 없으면 판정용 2주 캐시를 쓴다 (2026-10-31 사용자 지시)
@Service
public class ProfileService {

	private static final Logger log = LoggerFactory.getLogger(ProfileService.class);

	private final MemberRepository memberRepository;
	private final ProfileActivityRepository activityRepository;
	private final GrassCacheService grassCacheService;
	private final GrassHistoryCacheService grassHistoryCacheService;
	private final WarningRecalculationService recalculationService;
	private final TeamReadModel teamReadModel;
	private final GrassViewFillService grassViewFillService;
	private final GrassFetchFailures grassFetchFailures;
	private final GrassAutoRefreshService grassAutoRefreshService;
	private final JudgmentSourceRepository sourceRepository;
	private final Clock clock;

	public ProfileService(MemberRepository memberRepository, ProfileActivityRepository activityRepository,
			GrassCacheService grassCacheService, GrassHistoryCacheService grassHistoryCacheService,
			WarningRecalculationService recalculationService, TeamReadModel teamReadModel,
			GrassViewFillService grassViewFillService, GrassFetchFailures grassFetchFailures,
			GrassAutoRefreshService grassAutoRefreshService, JudgmentSourceRepository sourceRepository, Clock clock) {
		this.memberRepository = memberRepository;
		this.activityRepository = activityRepository;
		this.grassCacheService = grassCacheService;
		this.grassHistoryCacheService = grassHistoryCacheService;
		this.recalculationService = recalculationService;
		this.teamReadModel = teamReadModel;
		this.grassViewFillService = grassViewFillService;
		this.grassFetchFailures = grassFetchFailures;
		this.grassAutoRefreshService = grassAutoRefreshService;
		this.sourceRepository = sourceRepository;
		this.clock = clock;
	}

	// 없는 회원과 활성이 아닌 회원은 모두 없는 내용(E-53)으로 본다
	public ProfileView view(long viewerId, String memberId) {
		Member member = memberRepository.findById(InputRules.id(memberId))
				.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		return ProfileView.of(member, viewerId);
	}

	public int postCount(long memberId) {
		return (int) activityRepository.countPosts(memberId);
	}

	public int commentCount(long memberId) {
		return (int) activityRepository.countComments(memberId);
	}

	// 본인 프로필이고 전체 이력 캐시가 확실히 없으면(ABSENT) 2주 캐시를 먼저 채운 뒤 읽는다. 남의 프로필은 캐시만 읽는다.
	// 전체 이력을 읽지 못했으면(Redis 장애) 채우지 않고 2주 캐시만 읽는다
	public ProfileGrass grass(ProfileView profile) {
		return profile.isMine() ? readGrass(profile.id(), () -> ownGrass(profile)) : grass(profile.id());
	}

	// 갱신은 2주 캐시를 먼저 쓰고 전체 이력을 합친다. 2주 캐시 → 갱신 여부 → 전체 이력 순으로 읽어야
	// 전체 이력이 옛 값인데 갱신 중이 아니라고 답하지 않는다
	private Optional<ProfileGrass> ownGrass(ProfileView profile) {
		long memberId = profile.id();
		Optional<GrassSnapshot> twoWeeks = grassCacheService.findLatest(memberId);
		offerOwnRefresh(profile, twoWeeks);
		GrassHistoryCacheService.Lookup history = grassHistoryCacheService.lookup(memberId);
		if (history.state() == GrassCacheState.PRESENT) {
			return ofHistory(Optional.of(history.snapshot()));
		}
		if (history.state() == GrassCacheState.ABSENT) {
			grassViewFillService.fillOwn(memberId);
			return ofTwoWeeks(twoWeeks.isPresent() ? twoWeeks : grassCacheService.findLatest(memberId));
		}
		return ofTwoWeeks(twoWeeks);
	}

	// 본인 잔디를 뒤에서 다시 불러오는 중인가 (2026-12-22 사용자 결정). 남의 프로필은 늘 false
	public boolean grassRefreshing(ProfileView profile) {
		return profile.isMine() && profile.grassRefresh().decideOnce(() -> grassAutoRefreshService
				.offerOwn(profile.id(), grassCacheService.findLatest(profile.id())));
	}

	private void offerOwnRefresh(ProfileView profile, Optional<GrassSnapshot> twoWeeks) {
		profile.grassRefresh().decideOnce(() -> grassAutoRefreshService.offerOwn(profile.id(), twoWeeks));
	}

	// 잔디 상태용. 전체 이력 캐시가 확실히 없을 때만 채운다(Redis를 읽지 못하면 채우지 않음)
	private void fillIfMine(ProfileView profile) {
		if (profile.isMine() && grassHistoryCacheService.state(profile.id()) == GrassCacheState.ABSENT) {
			grassViewFillService.fillOwn(profile.id());
		}
	}

	// 잔디 상태 (PR-01 ⑦, E-08·E-32·E-39). 본인·타인이 같은 값이고 순서는 ProfileGrassStatus 주석대로다.
	// 아이디 변경은 이 서버가 그 회원의 지금 아이디로 마지막에 부른 잔디 조회가 IDENTITY_MISMATCH였을 때만이다
	public ProfileGrassStatus grassStatus(ProfileView profile) {
		fillIfMine(profile);
		long memberId = profile.id();
		try {
			if (identityMismatch(memberId, profile.githubLogin())) {
				return ProfileGrassStatus.IDENTITY_MISMATCH;
			}
			Optional<GrassSnapshot> twoWeeks = grassCacheService.findLatest(memberId);
			if (profile.isMine()) {
				offerOwnRefresh(profile, twoWeeks);
			}
			else {
				grassAutoRefreshService.offer(memberId, twoWeeks);
			}
			Optional<GrassSnapshot> history = grassHistoryCacheService.find(memberId);
			return grassState(false, memberId, twoWeeks, history).status();
		}
		catch (DataAccessException e) {
			log.warn("프로필 잔디 상태를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return ProfileGrassStatus.NOT_LOADED;
		}
	}

	// 잔디 상태와 비공개 기여 의심(E-39) 여부. 캐시는 부른 쪽이 읽어 넘기고 여기서는 GitHub를 부르지 않는다.
	// contributionsHidden은 상태 우선순위와 상관없이 E-39 조건만 본다(캐시가 둘 다 없으면 false)
	public GrassState grassState(long memberId, String githubLogin, Optional<GrassSnapshot> twoWeeks,
			Optional<GrassSnapshot> history) {
		return grassState(identityMismatch(memberId, githubLogin), memberId, twoWeeks, history);
	}

	private boolean identityMismatch(long memberId, String githubLogin) {
		return grassFetchFailures.lastFailure(memberId, githubLogin)
				.filter(reason -> reason == HoldReason.IDENTITY_MISMATCH)
				.isPresent();
	}

	private GrassState grassState(boolean identityMismatch, long memberId, Optional<GrassSnapshot> twoWeeks,
			Optional<GrassSnapshot> history) {
		if (twoWeeks.isEmpty() && history.isEmpty()) {
			return new GrassState(
					identityMismatch ? ProfileGrassStatus.IDENTITY_MISMATCH : ProfileGrassStatus.NOT_LOADED, false);
		}
		LocalDate today = LocalDate.now(clock.withZone(KST));
		int contributions = twoWeeks.map(GrassSnapshot::totalContributions)
				.orElseGet(() -> recentContributions(history.get(), GrassCacheService.defaultFrom(today)));
		boolean hidden = contributions == 0 && thisWeekRecordCount(memberId, today) > 0;
		ProfileGrassStatus status = identityMismatch ? ProfileGrassStatus.IDENTITY_MISMATCH
				: hidden ? ProfileGrassStatus.CONTRIBUTIONS_HIDDEN : ProfileGrassStatus.OK;
		return new GrassState(status, hidden);
	}

	public record GrassState(ProfileGrassStatus status, boolean contributionsHidden) {
	}

	// 2주 캐시가 없을 때 전체 이력에서 같은 구간(지난 주 월요일~)의 기여 합
	private static int recentContributions(GrassSnapshot history, LocalDate from) {
		return history.days().stream().filter(day -> !day.date().isBefore(from)).mapToInt(GrassDay::count).sum();
	}

	// 주간 활동 배너와 같은 집계: 이번 주 기록글 수(post_index)
	private int thisWeekRecordCount(long memberId, LocalDate today) {
		LocalDate monday = JudgmentWeek.mondayOf(today);
		return sourceRepository.countRecordPostsByDay(memberId, monday, monday.plusDays(6)).values().stream()
				.mapToInt(Integer::intValue).sum();
	}

	// 캐시가 없거나 Redis를 읽지 못하면 null: 화면이 "잔디를 불러오지 못했어요"(E-32)를 보여준다
	public ProfileGrass grass(long memberId) {
		return readGrass(memberId, () -> {
			Optional<GrassSnapshot> history = grassHistoryCacheService.find(memberId);
			if (history.isPresent()) {
				offerRefresh(memberId);
				return ofHistory(history);
			}
			return ofTwoWeeks(latestWithRefresh(memberId));
		});
	}

	private Optional<GrassSnapshot> latestWithRefresh(long memberId) {
		Optional<GrassSnapshot> latest = grassCacheService.findLatest(memberId);
		grassAutoRefreshService.offer(memberId, latest);
		return latest;
	}

	// 자동 갱신은 grass: 캐시의 갱신 시각으로 정한다. 전체 이력을 보여줄 때도 그 캐시를 한 번 읽는다
	private void offerRefresh(long memberId) {
		grassAutoRefreshService.offer(memberId, grassCacheService.findLatest(memberId));
	}

	private static Optional<ProfileGrass> ofHistory(Optional<GrassSnapshot> history) {
		return history.map(snapshot -> ProfileGrass.from(snapshot, GrassHistoryCacheService.joinedOn(history)));
	}

	// 2주 캐시로는 가입일을 모른다
	private static Optional<ProfileGrass> ofTwoWeeks(Optional<GrassSnapshot> twoWeeks) {
		return twoWeeks.map(snapshot -> ProfileGrass.from(snapshot, null));
	}

	private ProfileGrass readGrass(long memberId, Supplier<Optional<ProfileGrass>> reader) {
		try {
			return reader.get().orElse(null);
		}
		catch (DataAccessException e) {
			log.warn("프로필 잔디 캐시를 읽지 못했어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return null;
		}
	}

	public ProfileWarning warning(long memberId) {
		return ProfileWarning.of(recalculationService.calculate(memberId));
	}

	// 지금 소속인 공개 팀만. 비공개 팀은 목록에서 뺀다
	public List<ProfileTeam> publicTeams(long memberId) {
		return teamReadModel.findCurrentPublicTeams(memberId).stream()
				.map(team -> new ProfileTeam(team.id(), team.name(), team.description(), team.leader(),
						team.imageToken()))
				.toList();
	}

}
