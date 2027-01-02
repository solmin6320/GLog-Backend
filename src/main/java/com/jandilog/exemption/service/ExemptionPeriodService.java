package com.jandilog.exemption.service;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.springframework.dao.DataIntegrityViolationException;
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
import com.jandilog.common.validation.InputDateRange;
import com.jandilog.common.validation.InputRules;
import com.jandilog.exemption.domain.ExemptionPeriod;
import com.jandilog.exemption.dto.ExemptionPeriodChangePreview;
import com.jandilog.exemption.dto.ExemptionPeriodInput;
import com.jandilog.exemption.dto.ExemptionPeriodResponse;
import com.jandilog.exemption.dto.RetroExemptionPreview;
import com.jandilog.exemption.repository.ExemptionPeriodRepository;
import com.jandilog.exemption.repository.JudgmentLookupRepository;
import com.jandilog.judgment.domain.JudgmentStatus;
import com.jandilog.judgment.domain.SkipReason;
import com.jandilog.warning.repository.MemberLockRepository;
import com.jandilog.warning.service.WarningRecalculationService;

// 면제 기간 관리 (관리자, 기능명세서 7장 · DB명세서 1-12). 주 단위로 등록·수정·삭제하고 전체 회원에게 적용된다.
// 이미 판정된 주를 등록하거나 그 주로 옮기면 그 주의 통과·미달 판정이 면제로 바뀐다(소급, E-45). 화면은 미리보기를 먼저 부른다.
// 삭제하거나 다른 주로 옮기면 그렇게 바뀐 판정을 원래 통과·미달로 되돌린다 (기능명세서 7장, 2027-01-02 사용자 결정)
@Service
public class ExemptionPeriodService {

	static final int REASON_MAX_LENGTH = 200;
	static final String TARGET_TYPE = "EXEMPTION_PERIOD";
	private static final Set<JudgmentStatus> RETROACTIVE_TARGETS = EnumSet.of(JudgmentStatus.PASS, JudgmentStatus.FAIL);

	private final ExemptionPeriodRepository periodRepository;
	private final JudgmentLookupRepository lookupRepository;
	private final RetroactiveExemptionService retroactiveService;
	private final WarningRecalculationService recalculationService;
	private final MemberLockRepository memberLockRepository;
	private final AdminActionLogRepository actionLogRepository;
	private final Clock clock;

	public ExemptionPeriodService(ExemptionPeriodRepository periodRepository,
			JudgmentLookupRepository lookupRepository, RetroactiveExemptionService retroactiveService,
			WarningRecalculationService recalculationService, MemberLockRepository memberLockRepository,
			AdminActionLogRepository actionLogRepository, Clock clock) {
		this.periodRepository = periodRepository;
		this.lookupRepository = lookupRepository;
		this.retroactiveService = retroactiveService;
		this.recalculationService = recalculationService;
		this.memberLockRepository = memberLockRepository;
		this.actionLogRepository = actionLogRepository;
		this.clock = clock;
	}

	// 주차 최신순 커서 20개. 커서는 마지막 행의 주차
	@Transactional(readOnly = true)
	public CursorPage<ExemptionPeriodResponse> list(String cursor) {
		String raw = CursorCodec.decode(cursor);
		Pageable pageable = PageRequest.of(0, CursorCodec.PAGE_SIZE + 1);
		List<ExemptionPeriod> rows = raw == null
				? periodRepository.findAllByOrderByWeekStartDesc(pageable)
				: periodRepository.findByWeekStartLessThanOrderByWeekStartDesc(parseCursor(raw), pageable);
		PageSlice<ExemptionPeriod> page = PageSlice.of(rows, last -> CursorCodec.encode(last.getWeekStart().toString()));
		return new CursorPage<>(page.rows().stream().map(ExemptionPeriodResponse::from).toList(),
				page.nextCursor());
	}

	// 그 주를 면제 기간으로 두면 바뀌는 판정과 영향. 아무것도 바꾸지 않는다
	@Transactional(readOnly = true)
	public RetroExemptionPreview preview(String weekStart) {
		return retroactiveService.previewAll(InputRules.weekStart(weekStart));
	}

	// 지우거나(weekStart가 null) 다른 주로 옮기면 바뀌는 판정과 영향. 아무것도 바꾸지 않는다
	@Transactional(readOnly = true)
	public ExemptionPeriodChangePreview previewChange(String id, String weekStart) {
		ExemptionPeriod period = periodRepository.findById(InputRules.id(id))
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		LocalDate to = weekStart == null ? null : InputRules.weekStart(weekStart);
		if (period.getWeekStart().equals(to)) {
			return new ExemptionPeriodChangePreview(List.of(), 0, 0);
		}
		if (to != null) {
			requireFree(to);
		}
		return retroactiveService.previewChange(period.getWeekStart(), to);
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public ExemptionPeriodResponse create(long adminId, ExemptionPeriodInput input) {
		LocalDate week = InputRules.weekStart(input.weekStart());
		String reason = InputRules.reason(input.reason(), REASON_MAX_LENGTH, ErrorCode.REASON_REQUIRED);
		requireFree(week);
		// created_by FK가 등록 관리자 행을 잡기 전에 회원 전체를 id 오름차순으로 잠근다
		lockAllMembers();
		LocalDateTime now = LocalDateTime.now(clock);
		ExemptionPeriod saved = save(ExemptionPeriod.create(week, reason, adminId, now));
		applyRetroactively(week);
		logAction(adminId, AdminActionType.CREATE_EXEMPTION_PERIOD, saved, now);
		return ExemptionPeriodResponse.from(saved);
	}

	// 수정은 주가 그대로여도 admin_action_log에 남긴다 (Q-14).
	// 잠근 뒤에 읽어야 동시에 옮긴 다른 요청이 남긴 지금 주를 되돌린다
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public ExemptionPeriodResponse update(long adminId, String id, ExemptionPeriodInput input) {
		long periodId = InputRules.id(id);
		lockAllMembers();
		ExemptionPeriod period = periodRepository.findById(periodId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		LocalDate week = InputRules.weekStart(input.weekStart());
		String reason = InputRules.reason(input.reason(), REASON_MAX_LENGTH, ErrorCode.REASON_REQUIRED);
		LocalDate before = period.getWeekStart();
		boolean weekChanged = !week.equals(before);
		if (weekChanged) {
			requireFree(week);
		}
		LocalDateTime now = LocalDateTime.now(clock);
		period.change(week, reason, now);
		if (weekChanged) {
			save(period);
			retroactiveService.revert(before);
			applyRetroactively(week);
		}
		logAction(adminId, AdminActionType.UPDATE_EXEMPTION_PERIOD, period, now);
		return ExemptionPeriodResponse.from(period);
	}

	// 삭제도 admin_action_log에 남긴다. 대상 id는 지운 행의 id다 (Q-14).
	// 동시 삭제에서 진 요청은 지운 행이 없어 NOT_FOUND다 (Q-S05)
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void delete(long adminId, String id) {
		long periodId = InputRules.id(id);
		lockAllMembers();
		ExemptionPeriod period = periodRepository.findById(periodId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (periodRepository.deleteRowById(period.getId()) == 0) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		retroactiveService.revert(period.getWeekStart());
		logAction(adminId, AdminActionType.DELETE_EXEMPTION_PERIOD, period, LocalDateTime.now(clock));
	}

	private void logAction(long adminId, AdminActionType action, ExemptionPeriod period, LocalDateTime now) {
		actionLogRepository.save(AdminActionLog.of(adminId, action, TARGET_TYPE, Long.toString(period.getId()), null,
				now));
	}

	// 면제 기간은 전체 회원에 걸리므로 판정 저장과 겹치지 않게 모든 회원 행을 id 오름차순으로 잠근다 (Q-08).
	// 면제 기간 행을 쓰기 전에 불러 다른 FK 잠금보다 먼저 잡는다
	private void lockAllMembers() {
		recalculationService.lockMembers(memberLockRepository.findAllIds());
	}

	// 그 주에 통과·미달 판정을 가진 회원을 면제로 바꾼다. 회원 전체 잠금(lockAllMembers)을 잡은 뒤 대상 판정을 읽는다
	private void applyRetroactively(LocalDate week) {
		for (long memberId : lookupRepository.findMemberIdsByWeekAndStatusIn(week, RETROACTIVE_TARGETS)) {
			recalculationService.lockMember(memberId);
			retroactiveService.apply(memberId, week, SkipReason.EXEMPTION_PERIOD);
		}
	}

	private void requireFree(LocalDate week) {
		if (periodRepository.existsByWeekStart(week)) {
			throw new ApiException(ErrorCode.EXEMPTION_PERIOD_DUPLICATE);
		}
	}

	// week_start UNIQUE가 동시 등록을 막는다
	private ExemptionPeriod save(ExemptionPeriod period) {
		try {
			return periodRepository.saveAndFlush(period);
		} catch (DataIntegrityViolationException e) {
			throw new ApiException(ErrorCode.EXEMPTION_PERIOD_DUPLICATE);
		}
	}

	private static LocalDate parseCursor(String raw) {
		try {
			return InputDateRange.check(LocalDate.parse(raw));
		} catch (DateTimeException e) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
	}

}
