package com.jandilog.judgment.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// V1 weekly_judgment 매핑. (member_id, week_start) UNIQUE가 재실행 멱등의 근거다 (E-35)
@Entity
@Table(name = "weekly_judgment")
public class WeeklyJudgment {

	// 자동 재시도 상한 (Q-07: 10분 간격 3회). 소진되면 관리자 보류 목록에 오른다
	public static final int MAX_AUTO_RETRIES = 3;

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "member_id", nullable = false, updatable = false)
	private long memberId;

	@Column(name = "week_start", nullable = false, updatable = false)
	private LocalDate weekStart;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private JudgmentStatus status;

	@Enumerated(EnumType.STRING)
	@Column(name = "skip_reason")
	private SkipReason skipReason;

	@Enumerated(EnumType.STRING)
	@Column(name = "hold_reason")
	private HoldReason holdReason;

	@Column(name = "retry_count", nullable = false)
	private int retryCount;

	@Column(name = "verified_days")
	private Integer verifiedDays;

	@Column(name = "record_count")
	private Integer recordCount;

	// 소급 면제로 바뀌기 전의 통과·미달. 처음부터 면제였으면 null
	@Enumerated(EnumType.STRING)
	@Column(name = "status_before_exemption")
	private JudgmentStatus statusBeforeExemption;

	// 관리자 정정을 거쳤는가
	@Column(nullable = false)
	private boolean corrected;

	@Column(name = "judged_at")
	private LocalDateTime judgedAt;

	protected WeeklyJudgment() {
	}

	public static WeeklyJudgment of(long memberId, LocalDate weekStart, JudgmentResult result) {
		WeeklyJudgment judgment = new WeeklyJudgment();
		judgment.memberId = memberId;
		judgment.weekStart = weekStart;
		judgment.apply(result);
		return judgment;
	}

	// 계산 결과로 상태를 덮어쓴다. 보류 주를 재실행해 확정할 때도 쓴다
	public void apply(JudgmentResult result) {
		this.status = result.status();
		this.statusBeforeExemption = null;
		this.skipReason = result.skipReason();
		this.holdReason = result.holdReason();
		this.verifiedDays = result.verifiedDays();
		this.recordCount = result.recordCount();
		this.judgedAt = result.judgedAt();
	}

	// 소급 면제: 확정된 통과·미달 주를 면제로 바꾼다. 인증일·기록글 수와 일자별 근거는 그대로 둔다 (기능명세서 7장)
	public void applyExemption(SkipReason reason) {
		if (reason.status() != JudgmentStatus.EXEMPT) {
			throw new IllegalArgumentException("면제 사유가 아니에요: " + reason);
		}
		if (status == JudgmentStatus.PASS || status == JudgmentStatus.FAIL) {
			this.statusBeforeExemption = status;
		}
		this.status = JudgmentStatus.EXEMPT;
		this.skipReason = reason;
	}

	// 소급 면제를 풀어 바뀌기 전의 통과·미달로 되돌린다 (기능명세서 7장, 2027-01-02)
	public void revertExemption() {
		if (status != JudgmentStatus.EXEMPT || statusBeforeExemption == null) {
			throw new IllegalStateException("되돌릴 소급 면제가 아니에요: " + status);
		}
		this.status = statusBeforeExemption;
		this.skipReason = null;
		this.statusBeforeExemption = null;
	}

	// 면제 기간이 없어져도 승인된 개인 면제로 면제가 이어진다 (E-44)
	public void keepAsPersonalExemption() {
		if (status != JudgmentStatus.EXEMPT) {
			throw new IllegalStateException("면제 판정이 아니에요: " + status);
		}
		this.skipReason = SkipReason.PERSONAL_EXEMPTION;
	}

	// 조회 한도를 넘은 보류 주를 면제로 확정한다 (Q-15). 인증일·기록글 수는 없다
	public void expireHold(LocalDateTime now) {
		if (status != JudgmentStatus.HOLD) {
			throw new IllegalStateException("보류 판정만 면제로 확정할 수 있어요: " + status);
		}
		this.status = JudgmentStatus.EXEMPT;
		this.skipReason = SkipReason.LOOKUP_EXPIRED;
		this.holdReason = null;
		this.judgedAt = now;
	}

	// 조회 한도를 넘은 아이디 불일치 보류 주를 미달로 확정한다 (Q-S02, 2026-12-10). 잔디를 볼 수 없어 인증일·기록글 수와 일자별 근거는 없다
	public void failExpiredHold(LocalDateTime now) {
		if (status != JudgmentStatus.HOLD) {
			throw new IllegalStateException("보류 판정만 미달로 확정할 수 있어요: " + status);
		}
		this.status = JudgmentStatus.FAIL;
		this.skipReason = null;
		this.holdReason = null;
		this.verifiedDays = null;
		this.recordCount = null;
		this.judgedAt = now;
	}

	// 관리자 정정: 결과를 바꾸고 정정 표시를 남긴다. 면제로 정정하면 skipReason을 함께 넘긴다 (기능명세서 7장)
	public void correctTo(JudgmentStatus after, SkipReason skipReason) {
		if (after != JudgmentStatus.PASS && after != JudgmentStatus.FAIL && after != JudgmentStatus.EXEMPT) {
			throw new IllegalArgumentException("정정 결과는 통과·미달·면제만 가능해요: " + after);
		}
		if ((after == JudgmentStatus.EXEMPT) != (skipReason != null && skipReason.status() == after)) {
			throw new IllegalArgumentException("결과와 skipReason이 맞지 않아요");
		}
		this.status = after;
		this.statusBeforeExemption = null;
		this.skipReason = skipReason;
		this.holdReason = null;
		this.corrected = true;
	}

	// 자동 재시도 횟수. 상한(Q-07: 3회)과 간격은 호출한 쪽이 정한다
	public void increaseRetryCount() {
		this.retryCount++;
	}

	public JudgmentStatus getStatusBeforeExemption() {
		return statusBeforeExemption;
	}

	public boolean isConfirmed() {
		return status.isConfirmed();
	}

	// 아직 자동 재시도가 남은 보류. 아이디 불일치는 재시도로 풀리지 않아 대상이 아니다 (Q-09)
	public boolean isAutoRetryPending() {
		return status == JudgmentStatus.HOLD && holdReason == HoldReason.API_ERROR && retryCount < MAX_AUTO_RETRIES;
	}

	public Long getId() {
		return id;
	}

	public long getMemberId() {
		return memberId;
	}

	public LocalDate getWeekStart() {
		return weekStart;
	}

	public JudgmentStatus getStatus() {
		return status;
	}

	public SkipReason getSkipReason() {
		return skipReason;
	}

	public HoldReason getHoldReason() {
		return holdReason;
	}

	public int getRetryCount() {
		return retryCount;
	}

	public Integer getVerifiedDays() {
		return verifiedDays;
	}

	public Integer getRecordCount() {
		return recordCount;
	}

	public boolean isCorrected() {
		return corrected;
	}

	public LocalDateTime getJudgedAt() {
		return judgedAt;
	}

}
