package com.jandilog.common.exception;

import java.util.Map;

// 업무 규칙 위반을 ErrorCode로 던진다. 메시지는 ErrorCode의 사용자 문구만 쓴다
public class ApiException extends RuntimeException {

	private final ErrorCode errorCode;
	// extensions에 code와 함께 싣는 값 (예: retryAfterSeconds)
	private final Map<String, Object> extensions;

	public ApiException(ErrorCode errorCode) {
		this(errorCode, Map.of());
	}

	public ApiException(ErrorCode errorCode, Map<String, Object> extensions) {
		super(errorCode.name(), null, false, false);
		this.errorCode = errorCode;
		this.extensions = Map.copyOf(extensions);
	}

	public ErrorCode getErrorCode() {
		return errorCode;
	}

	public Map<String, Object> getExtensions() {
		return extensions;
	}

}
