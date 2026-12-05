package com.jandilog.judgment.service;

import com.jandilog.judgment.domain.HoldReason;

// 잔디 조회 실패. reason이 곧 판정 보류 사유(hold_reason)다. 메시지에 토큰·응답 본문을 싣지 않는다
public class GrassFetchException extends RuntimeException {

	private final HoldReason reason;
	// GitHub가 오류 상태로 답했을 때의 HTTP 상태. 통신 실패·응답 해석 실패는 null
	private final Integer httpStatus;

	public GrassFetchException(HoldReason reason, String message) {
		this(reason, null, message, null);
	}

	public GrassFetchException(HoldReason reason, String message, Throwable cause) {
		this(reason, null, message, cause);
	}

	public GrassFetchException(HoldReason reason, Integer httpStatus, String message, Throwable cause) {
		super(message, cause);
		this.reason = reason;
		this.httpStatus = httpStatus;
	}

	public HoldReason getReason() {
		return reason;
	}

	public Integer getHttpStatus() {
		return httpStatus;
	}

	// 실패 사유 분포 로그의 항목 이름. 사유와 HTTP 상태 숫자만 쓴다 (예: API_ERROR/429)
	public String failureKey() {
		return httpStatus == null ? reason.name() : reason.name() + "/" + httpStatus;
	}

	// 재시도로 풀리는 실패인가 (IDENTITY_MISMATCH는 본인 재로그인이 필요해 재시도해도 소용없다)
	public boolean isRetryable() {
		return reason == HoldReason.API_ERROR;
	}

}
