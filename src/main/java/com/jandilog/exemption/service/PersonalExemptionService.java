package com.jandilog.exemption.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.admin.domain.AdminActionLog;
import com.jandilog.admin.domain.AdminActionType;
import com.jandilog.admin.repository.AdminActionLogRepository;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.validation.InputRules;
import com.jandilog.exemption.domain.ExemptionPeriod;
import com.jandilog.exemption.domain.PersonalExemption;
import com.jandilog.exemption.domain.PersonalExemptionStatus;
import com.jandilog.exemption.dto.PersonalExemptionResponse;
import com.jandilog.exemption.dto.RetroExemptionPreview;
import com.jandilog.exemption.repository.ExemptionPeriodRepository;
import com.jandilog.exemption.repository.JudgmentLookupRepository;
import com.jandilog.exemption.repository.PersonalExemptionRepository;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.member.domain.Member;
import com.jandilog.member.dto.MemberBrief;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.query.TeamReadModel;
import com.jandilog.warning.service.WarningRecalculationService;

// 개인 면제: 팀장이 요청·취소하고 관리자가 승인·거절한다 (기능명세서 7장 · DB명세서 1-13).
// 승인하면 회원 전체의 그 주 판정이 빠지고, 이미 판정된 주면 통과·미달이 면제로 바뀐다(소급, E-45).
// 같은 회원·주의 중복 요청 검사와 승인·거절은 회원 행 락 안에서 한다 (Q-08)
@Service
public class PersonalExemptionService {

	private static final Logger log = LoggerFactory.getLogger(PersonalExemptionService.class);

	// TM-08 ③ 사유 200자 이내 (제안)
	static final int REQUEST_REASON_MAX_LENGTH = 200;
	static final int REJECT_REASON_MAX_LENGTH = 500;
	static final String TARGET_TYPE = "PERSONAL_EXEMPTION";
	private static final Set<PersonalExemptionStatus> OPEN_STATUSES = EnumSet.of(PersonalExemptionStatus.PENDING,
			PersonalExemptionStatus.APPROVED);

	private final PersonalExemptionRepository exemptionRepository;
	private final ExemptionPeriodRepository periodRepository;
	private final JudgmentLookupRepository judgmentLookup;
	private final MemberRepository memberRepository;
	private final TeamReadModel teams;
	private final WarningRecalculationService recalculationService;
	private final RetroactiveExemptionService retroactiveService;
	private final AdminActionLogRepository actionLogRepository;
	private final Clock clock;

	public PersonalExemptionService(PersonalExemptionRepository exemptionRepository,
			ExemptionPeriodRepository periodRepository, JudgmentLookupRepository judgmentLookup,
			MemberRepository memberRepository, TeamReadModel teams,
			WarningRecalculationService recalculationService, RetroactiveExemptionService retroactiveService,
			AdminActionLogRepository actionLogRepository, Clock clock) {
		this.exemptionRepository = exemptionRepository;
		this.periodRepository = periodRepository;
		this.judgmentLookup = judgmentLookup;
		this.memberRepository = memberRepository;
		this.teams = teams;
		this.recalculationService = recalculationService;
		this.retroactiveService = retroactiveService;
		this.actionLogRepository = actionLogRepository;
		this.clock = clock;
	}

	// 그 팀의 팀장이 팀원(또는 본인)과 주간을 골라 요청한다. 관리자라도 남의 팀 팀장 자격은 없다 (기능명세서 9장)
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public PersonalExemptionResponse request(long requesterId, String teamId, String memberId, String weekStart,
			String reason) {
		long team = InputRules.id(teamId);
		long target = InputRules.id(memberId);
		LocalDate week = InputRules.weekStart(weekStart);
		String text = InputRules.reason(reason, REQUEST_REASON_MAX_LENGTH, ErrorCode.REASON_REQUIRED);

		long leaderId = teams.findLeaderIdOfAliveTeam(team).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (leaderId != requesterId) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		if (target != requesterId && !teams.isCurrentMember(team, target)) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}

		// requested_by FK로 팀장 행도 참조하므로 대상과 함께 id 오름차순으로 잠근다
		recalculationService.lockMembers(List.of(target, requesterId));
		if (exemptionRepository.existsByMemberIdAndWeekStartAndStatusIn(target, week, OPEN_STATUSES)) {
			throw new ApiException(ErrorCode.EXEMPTION_REQUEST_DUPLICATE);
		}
		PersonalExemption saved = exemptionRepository
				.saveAndFlush(PersonalExemption.request(target, requesterId, week, text, LocalDateTime.now(clock)));
		return toResponses(List.of(saved)).get(0);
	}

	// 요청한 본인이 취소한다. 대기 중이거나, 승인됐지만 그 주 판정이 아직 확정되지 않았을 때만 (2026-12-26 사용자 결정).
	// 취소한 요청은 지운다. 지운 뒤에는 그 주가 다시 판정을 받고 같은 주를 새로 요청할 수 있다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void cancel(long requesterId, String id) {
		long exemptionId = InputRules.id(id);
		long memberId = exemptionRepository.findMemberIdByIdAndRequestedBy(exemptionId, requesterId)
				.orElseThrow(() -> new ApiException(exemptionRepository.existsById(exemptionId) ? ErrorCode.FORBIDDEN
						: ErrorCode.NOT_FOUND));
		recalculationService.lockMember(memberId);
		PersonalExemption exemption = exemptionRepository.findById(exemptionId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!canCancel(exemption, confirmedWeeks(List.of(exemption)))) {
			throw new ApiException(ErrorCode.ALREADY_HANDLED);
		}
		exemptionRepository.delete(exemption);
		log.info("개인 면제 취소: exemptionId={}, requesterId={}, memberId={}, weekStart={}, status={}", exemptionId,
				requesterId, memberId, exemption.getWeekStart(), exemption.getStatus());
	}

	private record MemberWeek(long memberId, LocalDate weekStart) {
	}

	private static boolean canCancel(PersonalExemption exemption, Set<MemberWeek> confirmed) {
		return switch (exemption.getStatus()) {
			case PENDING -> true;
			case APPROVED -> !confirmed.contains(new MemberWeek(exemption.getMemberId(), exemption.getWeekStart()));
			case REJECTED -> false;
		};
	}

	// 승인된 요청의 회원·주 가운데 판정이 확정된 것
	private Set<MemberWeek> confirmedWeeks(List<PersonalExemption> rows) {
		List<PersonalExemption> approved = rows.stream()
				.filter(row -> row.getStatus() == PersonalExemptionStatus.APPROVED).toList();
		if (approved.isEmpty()) {
			return Set.of();
		}
		return judgmentLookup.findConfirmed(approved.stream().map(PersonalExemption::getMemberId).distinct().toList(),
				approved.stream().map(PersonalExemption::getWeekStart).distinct().toList()).stream()
				.map(judgment -> new MemberWeek(judgment.getMemberId(), judgment.getWeekStart()))
				.collect(Collectors.toSet());
	}

	// 내가 보낸 요청 목록. 최신순 커서 20개 (TM-08 ⑤)
	@Transactional(readOnly = true)
	public CursorPage<PersonalExemptionResponse> listMine(long requesterId, String cursor) {
		long before = CursorCodec.decodeLong(cursor, Long.MAX_VALUE);
		List<PersonalExemption> rows = exemptionRepository.findByRequestedByAndIdLessThanOrderByIdDesc(requesterId,
				before, page());
		return toPage(rows);
	}

	// 관리자 목록. 기본은 대기 건, 상태별 최신순 커서 20개 (AD-01 면제 관리 ⑦)
	@Transactional(readOnly = true)
	public CursorPage<PersonalExemptionResponse> listForAdmin(PersonalExemptionStatus status, String cursor) {
		long before = CursorCodec.decodeLong(cursor, Long.MAX_VALUE);
		List<PersonalExemption> rows = exemptionRepository.findByStatusAndIdLessThanOrderByIdDesc(
				status == null ? PersonalExemptionStatus.PENDING : status, before, page());
		return toPage(rows);
	}

	// 승인하면 바뀌는 판정과 영향. 이미 판정된 주가 아니면 소급은 없다. 아무것도 바꾸지 않는다
	@Transactional(readOnly = true)
	public RetroExemptionPreview previewApproval(String id) {
		PersonalExemption exemption = exemptionRepository.findById(InputRules.id(id))
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!exemption.isPending()) {
			throw new ApiException(ErrorCode.ALREADY_HANDLED);
		}
		return retroactiveService.previewMember(exemption.getMemberId(), exemption.getWeekStart());
	}

	// 승인한 관리자는 같은 트랜잭션에서 admin_action_log에 남긴다 (Q-14)
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public PersonalExemptionResponse approve(long adminId, String id) {
		PersonalExemption exemption = lockAndLoadPending(InputRules.id(id));
		LocalDateTime now = LocalDateTime.now(clock);
		exemption.approve(now);
		retroactiveService.apply(exemption.getMemberId(), exemption.getWeekStart(), SkipReason.PERSONAL_EXEMPTION);
		logAction(adminId, AdminActionType.APPROVE_PERSONAL_EXEMPTION, exemption, null, now);
		return toResponses(List.of(exemption)).get(0);
	}

	// 거절은 사유 입력이 필수다 (E-48, 제안). 거절한 관리자와 사유를 admin_action_log에 남긴다 (Q-14)
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public PersonalExemptionResponse reject(long adminId, String id, String rejectReason) {
		String reason = InputRules.reason(rejectReason, REJECT_REASON_MAX_LENGTH, ErrorCode.REJECT_REASON_REQUIRED);
		PersonalExemption exemption = lockAndLoadPending(InputRules.id(id));
		LocalDateTime now = LocalDateTime.now(clock);
		exemption.reject(reason, now);
		logAction(adminId, AdminActionType.REJECT_PERSONAL_EXEMPTION, exemption, reason, now);
		return toResponses(List.of(exemption)).get(0);
	}

	private void logAction(long adminId, AdminActionType action, PersonalExemption exemption, String reason,
			LocalDateTime now) {
		actionLogRepository.save(AdminActionLog.of(adminId, action, TARGET_TYPE, Long.toString(exemption.getId()),
				reason, now));
	}

	// 대상 회원 락을 먼저 잡고 요청을 읽는다. 락 뒤에 읽어야 다른 관리자가 먼저 처리한 결과가 보인다
	private PersonalExemption lockAndLoadPending(long id) {
		long memberId = exemptionRepository.findMemberIdById(id)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		recalculationService.lockMember(memberId);
		PersonalExemption exemption = exemptionRepository.findById(id)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!exemption.isPending()) {
			throw new ApiException(ErrorCode.ALREADY_HANDLED);
		}
		return exemption;
	}

	private CursorPage<PersonalExemptionResponse> toPage(List<PersonalExemption> rows) {
		PageSlice<PersonalExemption> page = PageSlice.of(rows, last -> CursorCodec.encode(last.getId()));
		return new CursorPage<>(toResponses(page.rows()), page.nextCursor());
	}

	// 대상·요청자 표시 정보와 면제 기간 겹침(E-44)을 목록 단위로 한 번에 읽는다
	private List<PersonalExemptionResponse> toResponses(List<PersonalExemption> rows) {
		Set<Long> memberIds = new HashSet<>();
		Set<LocalDate> weeks = new HashSet<>();
		for (PersonalExemption row : rows) {
			memberIds.add(row.getMemberId());
			memberIds.add(row.getRequestedBy());
			weeks.add(row.getWeekStart());
		}
		Map<Long, MemberBrief> members = memberRepository.findAllById(memberIds).stream()
				.collect(Collectors.toMap(Member::getId, MemberBrief::from));
		Set<LocalDate> periodWeeks = periodRepository.findByWeekStartIn(weeks).stream()
				.map(ExemptionPeriod::getWeekStart).collect(Collectors.toSet());
		Set<MemberWeek> confirmed = confirmedWeeks(rows);
		return rows.stream()
				.map(row -> PersonalExemptionResponse.of(row, members.get(row.getMemberId()),
						members.get(row.getRequestedBy()), periodWeeks.contains(row.getWeekStart()),
						canCancel(row, confirmed)))
				.toList();
	}

	private static Pageable page() {
		return PageRequest.of(0, CursorCodec.PAGE_SIZE + 1);
	}

}
