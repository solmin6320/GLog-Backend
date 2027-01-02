package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.judgment.domain.GrassLookup;
import com.jandilog.judgment.domain.GrassLookupLimit;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.domain.JudgmentCalculator;
import com.jandilog.judgment.domain.JudgmentInput;
import com.jandilog.judgment.domain.JudgmentResult;
import com.jandilog.judgment.domain.JudgmentTeam;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.judgment.domain.WeeklyJudgment;
import com.jandilog.judgment.dto.GrassSnapshot;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentTeamRepository;
import com.jandilog.judgment.repository.WeeklyJudgmentRepository;
import com.jandilog.judgment.service.JudgmentRecordService.Outcome;
import com.jandilog.judgment.service.JudgmentRecordService.Type;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;

// 한 회원의 한 주를 판정한다 (FC-02, DB명세서 4-2): 입력 수집 → 잔디 확보 → 계산 → 저장.
// 잔디 조회(외부 호출)는 DB 트랜잭션 밖에서 하고, 회원 락은 저장 단계(JudgmentRecordService)에서만 잡는다.
// 조회가 길어 그 사이 면제가 승인될 수 있으니 락 안에서 면제를 다시 확인한다.
// 이미 확정된 주는 GitHub를 부르지 않고 건너뛴다. 보류 주는 저장된 소속 스냅샷으로 다시 돈다 (E-35, E-37).
// 조회 한도(62일) 밖 주는 GitHub를 부르지 않는다: 제외·면제 사유가 있으면 그 사유로 저장하고, 없으면 보류 행은 사유째 그대로 두고
// (Q-S01, 정리는 JudgmentGapService) 행이 없는 주는 면제(LOOKUP_EXPIRED)로 저장한다 (Q-15, Q-S04)
@Service
public class MemberJudgmentService {

	private static final Logger log = LoggerFactory.getLogger(MemberJudgmentService.class);

	private final MemberRepository memberRepository;
	private final WeeklyJudgmentRepository judgmentRepository;
	private final JudgmentTeamRepository teamRepository;
	private final JudgmentSourceRepository sourceRepository;
	private final GrassCacheService grassCacheService;
	private final JudgmentRecordService recordService;
	private final JudgmentCalculator calculator;
	private final Clock clock;

	public MemberJudgmentService(MemberRepository memberRepository, WeeklyJudgmentRepository judgmentRepository,
			JudgmentTeamRepository teamRepository, JudgmentSourceRepository sourceRepository,
			GrassCacheService grassCacheService, JudgmentRecordService recordService, Clock clock) {
		this.memberRepository = memberRepository;
		this.judgmentRepository = judgmentRepository;
		this.teamRepository = teamRepository;
		this.sourceRepository = sourceRepository;
		this.grassCacheService = grassCacheService;
		this.recordService = recordService;
		this.calculator = new JudgmentCalculator(clock);
		this.clock = clock;
	}

	public Outcome judge(long memberId, LocalDate weekStart) {
		return judge(memberId, weekStart, false);
	}

	// autoRetry: 스케줄러의 자동 재시도일 때 true. 관리자 재실행은 false라 재시도 횟수를 올리지 않는다
	public Outcome judge(long memberId, LocalDate weekStart, boolean autoRetry) {
		return judge(memberId, weekStart, autoRetry, LocalDate.now(clock.withZone(KST)));
	}

	// today: 조회 한도를 따지는 날. 잔디 조회도 같은 날을 기준으로 해서 자정을 넘겨도 구간이 한도를 넘지 않는다 (Q-S03)
	public Outcome judge(long memberId, LocalDate weekStart, boolean autoRetry, LocalDate today) {
		WeeklyJudgment existing = judgmentRepository.findByMemberIdAndWeekStart(memberId, weekStart).orElse(null);
		if (existing != null && existing.isConfirmed()) {
			return new Outcome(Type.SKIPPED_CONFIRMED, existing);
		}
		boolean expired = GrassLookupLimit.isExpired(weekStart, today);
		Member member = memberRepository.findById(memberId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));

		// 소속은 그 주에 하루라도 속했던 팀 (Q-04, 2026-12-09 변경). 보류 재실행은 처음 박아둔 스냅샷을 그대로 쓴다
		Set<Long> teamIds = existing != null
				? teamRepository.findByJudgmentId(existing.getId()).stream().map(JudgmentTeam::getTeamId)
						.collect(Collectors.toSet())
				: sourceRepository.findTeamIdsDuringWeek(memberId, weekStart);
		Map<LocalDate, Integer> recordPosts = sourceRepository.countRecordPostsByDay(memberId, weekStart,
				weekStart.plusDays(6));

		// 그 주에 하루라도 정지였으면 제외한다. 정기 판정·기동 보충·빈 판정 채우기·보류 재시도가 모두 여기를 지난다 (기능명세서 9장)
		JudgmentInput withoutGrass = new JudgmentInput(weekStart, teamIds, member.getFirstTeamJoinedAt(),
				sourceRepository.isExemptionPeriod(weekStart),
				sourceRepository.hasApprovedPersonalExemption(memberId, weekStart), null, recordPosts,
				sourceRepository.wasSuspendedDuringWeek(memberId, weekStart));
		// 제외·면제 주와 조회 한도 밖 주는 잔디를 조회하지 않는다 (FC-02)
		boolean skipped = JudgmentCalculator.skipReason(withoutGrass) != null;
		// 한도 밖 보류는 등록된 면제가 없으면 사유째 그대로 둔다 (Q-S01)
		if (existing != null && expired && !skipped) {
			return new Outcome(Type.SKIPPED_EXPIRED, existing);
		}
		GrassLookup grass = skipped || expired ? null : lookupGrass(member, weekStart, today);
		JudgmentInput input = new JudgmentInput(weekStart, teamIds, member.getFirstTeamJoinedAt(),
				withoutGrass.exemptionPeriod(), withoutGrass.personalExemption(), grass, recordPosts,
				withoutGrass.suspendedInWeek());

		JudgmentResult result = expired && !skipped
				? JudgmentResult.skipped(SkipReason.LOOKUP_EXPIRED, LocalDateTime.now(clock.withZone(KST)))
				: calculator.judge(input);
		return recordService.record(memberId, weekStart, result, teamIds, autoRetry,
				locked -> recheckExemption(memberId, input, locked));
	}

	// 회원 락을 잡은 뒤 면제를 다시 읽는다. 잔디 조회 사이에 승인·등록된 면제는 소급 면제가 닿지 못하므로(판정 행이 아직 없다)
	// 여기서 면제 결과로 바꿔 저장한다 (기능명세서 5장 "면제 주간은 판정하지 않는다", 7장). 조회 한도 면제보다 등록된 면제가 앞선다
	private JudgmentResult recheckExemption(long memberId, JudgmentInput input, JudgmentResult result) {
		if (result.skipReason() == SkipReason.PERSONAL_EXEMPTION || result.skipReason() == SkipReason.EXEMPTION_PERIOD) {
			return recheckCancelledExemption(memberId, input);
		}
		if (result.skipReason() != null && result.skipReason() != SkipReason.LOOKUP_EXPIRED) {
			return result;
		}
		JudgmentInput latest = new JudgmentInput(input.weekStart(), input.teamIdsInWeek(), input.firstTeamJoinedAt(),
				sourceRepository.isExemptionPeriod(input.weekStart()),
				sourceRepository.hasApprovedPersonalExemption(memberId, input.weekStart()), input.grass(),
				input.recordPostCounts(), input.suspendedInWeek());
		return JudgmentCalculator.skipReason(latest) == null ? result : calculator.judge(latest);
	}

	// 면제로 계산한 사이 팀장이 개인 면제를 취소했거나 관리자가 면제 기간을 지웠으면 면제로 확정하지 않는다.
	// 남은 면제가 없으면 잔디를 조회하지 않은 상태라 보류로 저장하고, 재시도가 잔디를 읽어 다시 판정한다
	private JudgmentResult recheckCancelledExemption(long memberId, JudgmentInput input) {
		return calculator.judge(new JudgmentInput(input.weekStart(), input.teamIdsInWeek(), input.firstTeamJoinedAt(),
				sourceRepository.isExemptionPeriod(input.weekStart()),
				sourceRepository.hasApprovedPersonalExemption(memberId, input.weekStart()),
				GrassLookup.failed(HoldReason.API_ERROR), input.recordPostCounts(), input.suspendedInWeek()));
	}

	// 잔디 확보: 오늘 캐시를 쓰고 없으면 GitHub를 한 번 부른다. 실패는 그 회원만 보류 사유로 바꾼다 (Q-09)
	private GrassLookup lookupGrass(Member member, LocalDate weekStart, LocalDate today) {
		try {
			GrassSnapshot snapshot = grassCacheService.getOrFetchCovering(member.getId(), member.getGithubId(),
					member.getGithubLogin(), weekStart, today);
			return GrassLookup.available(snapshot.hasGrassBetween(weekStart, weekStart.plusDays(6)));
		}
		catch (GrassFetchException e) {
			log.warn("잔디 조회 실패로 보류 memberId={} weekStart={} reason={}", member.getId(), weekStart, e.getReason());
			return GrassLookup.failed(e.getReason());
		}
		catch (IllegalArgumentException e) {
			// 조회 구간이 GitHub 조회 한도를 넘을 만큼 오래됨: 잔디를 확보하지 못했으니 틀린 판정 대신 보류한다
			log.warn("잔디 확보 실패로 보류 memberId={} weekStart={} type={}", member.getId(), weekStart,
					e.getClass().getSimpleName());
			return GrassLookup.failed(HoldReason.API_ERROR);
		}
	}

}
