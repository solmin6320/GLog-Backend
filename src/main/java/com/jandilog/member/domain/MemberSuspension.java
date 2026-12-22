package com.jandilog.member.domain;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// V10 member_suspension 매핑. 정지 한 번이 한 행이고 released_at이 NULL이면 지금 정지 중이다 (기능명세서 9장 '회원 관리')
@Entity
@Table(name = "member_suspension")
public class MemberSuspension {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	private Long id;

	@Column(name = "member_id", nullable = false, updatable = false)
	private long memberId;

	@Column(name = "suspended_at", nullable = false, updatable = false)
	private LocalDateTime suspendedAt;

	@Column(name = "suspended_by", nullable = false, updatable = false)
	private long suspendedBy;

	@Column(nullable = false, updatable = false, length = 500)
	private String reason;

	@Column(name = "released_at")
	private LocalDateTime releasedAt;

	@Column(name = "released_by")
	private Long releasedBy;

	protected MemberSuspension() {
	}

	public static MemberSuspension start(long memberId, long adminId, String reason, LocalDateTime now) {
		MemberSuspension suspension = new MemberSuspension();
		suspension.memberId = memberId;
		suspension.suspendedBy = adminId;
		suspension.reason = reason;
		suspension.suspendedAt = now;
		return suspension;
	}

	public void release(long adminId, LocalDateTime now) {
		this.releasedBy = adminId;
		this.releasedAt = now;
	}

	public Long getId() {
		return id;
	}

	public long getMemberId() {
		return memberId;
	}

	public LocalDateTime getSuspendedAt() {
		return suspendedAt;
	}

	public long getSuspendedBy() {
		return suspendedBy;
	}

	public String getReason() {
		return reason;
	}

	public LocalDateTime getReleasedAt() {
		return releasedAt;
	}

	public Long getReleasedBy() {
		return releasedBy;
	}

}
