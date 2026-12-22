package com.jandilog.profile.github;

// 레포 첫 화면 조회 실패. 메시지에 토큰·응답 본문을 싣지 않는다
public class RepositoryFetchException extends RuntimeException {

	public enum Kind {
		// 지워졌거나 비공개·이름 변경·다른 계정 것. 캐시도 지운다
		GONE,
		// GitHub 한도·토큰 문제. 이번 갱신을 멈춘다
		STOP,
		// 그 밖의 실패. 이전 캐시를 그대로 두고 다음 날 다시 받는다
		FAILED
	}

	private final Kind kind;

	public RepositoryFetchException(Kind kind, String message) {
		this(kind, message, null);
	}

	public RepositoryFetchException(Kind kind, String message, Throwable cause) {
		super(message, cause);
		this.kind = kind;
	}

	public Kind getKind() {
		return kind;
	}

}
