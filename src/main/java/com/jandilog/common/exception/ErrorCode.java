package com.jandilog.common.exception;

import org.springframework.graphql.execution.ErrorType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;

import com.jandilog.common.security.Authorities;

// 사용자에게 보이는 문구는 화면설계서 5-4의 해요체 그대로. 내부 정보는 싣지 않는다 (E-52)
public enum ErrorCode {

	// E-03
	UNAUTHENTICATED(ErrorType.UNAUTHORIZED, 401, "로그인이 만료됐어요. 다시 로그인해 주세요."),
	// 이용 정지 계정: me만 쓸 수 있다 (기능명세서 9장 '회원 관리', AU-03)
	ACCOUNT_SUSPENDED(ErrorType.FORBIDDEN, 403, "이용이 정지된 계정이에요."),
	// E-09
	FORBIDDEN(ErrorType.FORBIDDEN, 403, "이 페이지에 들어올 권한이 없어요."),
	// E-05, E-06
	AUTH_CODE_INVALID(ErrorType.BAD_REQUEST, 400, "로그인 정보가 만료됐어요. 처음부터 다시 해주세요."),
	// E-10
	TEAM_CODE_NOT_FOUND(ErrorType.BAD_REQUEST, 400, "그런 초대코드가 없어요. 다시 확인해 주세요."),
	// E-11
	TEAM_ALREADY_JOINED(ErrorType.BAD_REQUEST, 409, "이미 참가한 팀이에요."),
	// E-12: 추방 사실과 남은 차단 기간을 드러내지 않는다
	TEAM_JOIN_BLOCKED(ErrorType.FORBIDDEN, 403, "이 팀에는 참가할 수 없어요. 팀장에게 문의해 주세요."),
	// E-15
	INVITEE_NOT_FOUND(ErrorType.NOT_FOUND, 404, "그 아이디의 회원을 찾을 수 없어요. 먼저 가입해야 초대할 수 있어요."),
	// E-16
	INVITEE_ALREADY_MEMBER(ErrorType.BAD_REQUEST, 409, "이미 팀에 있는 회원이에요."),
	// 기획서에 없는 문구(임시): 같은 사람에게 대기 중인 초대가 이미 있음
	INVITATION_DUPLICATE(ErrorType.BAD_REQUEST, 409, "이미 초대를 보냈어요."),
	// E-17
	INVITATION_ALREADY_JOINED(ErrorType.BAD_REQUEST, 409, "이미 참가한 팀이에요. 초대는 정리했어요."),
	// E-18
	TEAM_GONE(ErrorType.NOT_FOUND, 404, "없어진 팀이에요."),
	// E-20: 넘겨받을 팀원이 없는 팀장은 나갈 수 없고 팀 삭제만 가능하다. 문구는 삭제 확인 질문이다.
	// 넘길 팀원이 있으면 자동으로 넘기고 나가므로 E-19(LEADER_MUST_TRANSFER)는 없앴다 (2026-12-14)
	LEADER_LAST_MEMBER(ErrorType.BAD_REQUEST, 409, "혼자 있는 팀이에요. 나가면 팀이 삭제돼요. 삭제할까요?"),
	// S2-06: 유효 경고가 남은 팀은 팀장이 삭제할 수 없다
	TEAM_HAS_ACTIVE_WARNINGS(ErrorType.BAD_REQUEST, 409, "경고가 남아 있는 팀은 삭제할 수 없어요. 시스템 관리자에게 요청해 주세요."),
	// EX-TM02-01
	TEAM_NAME_REQUIRED(ErrorType.BAD_REQUEST, 400, "팀 이름을 입력해 주세요."),
	// 기획서에 없는 문구(임시): 팀원이 아닌 사람을 추방·위임 대상으로 지정
	TEAM_MEMBER_NOT_FOUND(ErrorType.NOT_FOUND, 404, "그 팀원을 찾을 수 없어요."),
	// 기획서에 없는 문구(임시): 글에 소속이 아니거나 삭제된 팀을 연결
	POST_TEAM_INVALID(ErrorType.BAD_REQUEST, 400, "연결할 수 없는 팀이에요. 내가 속한 팀만 고를 수 있어요."),
	// E-53
	NOT_FOUND(ErrorType.NOT_FOUND, 404, "찾는 내용이 없어요. 삭제됐을 수 있어요."),
	// 기획서에 없는 문구(임시): 이미 다른 관리자가 처리한 회원
	CONFLICT(ErrorType.BAD_REQUEST, 409, "이미 처리된 회원이에요. 목록을 새로고침해 주세요."),
	// 기획서에 없는 문구(임시): 잘못된 입력
	INVALID_INPUT(ErrorType.BAD_REQUEST, 400, "요청 내용을 확인해 주세요."),
	// 기획서에 없는 문구(임시): 쿼리 깊이·복잡도 한도 초과
	QUERY_TOO_COMPLEX(ErrorType.BAD_REQUEST, 400, "요청이 너무 복잡해요. 조건을 줄여서 다시 시도해 주세요."),
	// E-31, EX-BD03-02, EX-BD04-02: 삭제된 글은 404 화면이 아니라 삭제 안내
	POST_DELETED(ErrorType.NOT_FOUND, 410, "삭제된 글이에요."),
	// E-29
	INVALID_COMMIT_URL(ErrorType.BAD_REQUEST, 400, "GitHub 커밋 주소 형식이 아니에요."),
	// E-30
	TAG_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 400, "태그는 5개까지 달 수 있어요."),
	// 기획서에 없는 문구(임시): 태그 한 개가 20자 초과 (E-30은 개수 문구만 있음)
	TAG_TOO_LONG(ErrorType.BAD_REQUEST, 400, "태그는 20자까지 쓸 수 있어요."),
	// 필수 항목 5000자 초과 (사용자 확정 2026-10-06). 문구는 5-2-8 입력 검증 표준형 "{항목}은 {N}자까지 쓸 수 있어요."
	POST_PROBLEM_TOO_LONG(ErrorType.BAD_REQUEST, 400, "문제는 5000자까지 쓸 수 있어요."),
	POST_CAUSE_TOO_LONG(ErrorType.BAD_REQUEST, 400, "원인은 5000자까지 쓸 수 있어요."),
	POST_SOLUTION_TOO_LONG(ErrorType.BAD_REQUEST, 400, "해결은 5000자까지 쓸 수 있어요."),
	POST_DID_TOO_LONG(ErrorType.BAD_REQUEST, 400, "한 일은 5000자까지 쓸 수 있어요."),
	POST_LEARNED_TOO_LONG(ErrorType.BAD_REQUEST, 400, "배운 점은 5000자까지 쓸 수 있어요."),
	// 관련 커밋 링크 5개 초과 (사용자 확정 2026-10-06). E-30의 태그 개수 문구와 같은 꼴
	POST_COMMIT_URLS_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 400, "관련 커밋 링크는 5개까지 달 수 있어요."),
	// EX-BD04-01
	TITLE_REQUIRED(ErrorType.BAD_REQUEST, 400, "제목을 입력해 주세요."),
	// E-61, EX-BD01-01
	SEARCH_TOO_SHORT(ErrorType.BAD_REQUEST, 400, "2자 이상 입력해 주세요."),
	// E-63
	SEARCH_TOO_LONG(ErrorType.BAD_REQUEST, 400, "검색어는 50자까지 쓸 수 있어요."),
	// EX-AD01-02: 고정 공지는 서버가 삭제를 거부
	SYSTEM_NOTICE_UNDELETABLE(ErrorType.FORBIDDEN, 403, "고정 공지는 삭제할 수 없어요."),
	// E-47
	EXEMPTION_REQUEST_DUPLICATE(ErrorType.BAD_REQUEST, 409, "이미 요청한 주간이에요."),
	// E-48
	REJECT_REASON_REQUIRED(ErrorType.BAD_REQUEST, 400, "거절 사유를 입력해 주세요."),
	// 기획서에 없는 문구(임시): 사유 입력 누락 (면제 기간·면제 요청·판정 정정)
	REASON_REQUIRED(ErrorType.BAD_REQUEST, 400, "사유를 입력해 주세요."),
	// 기획서에 없는 문구(임시): 같은 주에 면제 기간이 이미 있음
	EXEMPTION_PERIOD_DUPLICATE(ErrorType.BAD_REQUEST, 409, "이미 면제 기간으로 등록된 주예요."),
	// EX-AD01-03: 보류·같은 결과·제외를 면제가 아닌 결과로·소속 스냅샷 없는 미달 정정 (기능명세서 7장)
	JUDGMENT_NOT_CORRECTABLE(ErrorType.BAD_REQUEST, 400, "이 판정은 지금 정정할 수 없어요."),
	// EX-AD01-04: 미리보기 뒤 다른 관리자가 먼저 바꿈 (기능명세서 7장)
	JUDGMENT_CHANGED(ErrorType.BAD_REQUEST, 409, "다른 변경이 먼저 반영됐어요. 바뀐 결과를 다시 확인해 주세요."),
	// 기획서에 없는 문구(임시): 이미 다른 관리자가 처리한 요청·경고
	ALREADY_HANDLED(ErrorType.BAD_REQUEST, 409, "이미 처리된 항목이에요. 목록을 새로고침해 주세요."),
	// 기획서에 없는 문구(임시): 벌칙 대상이 아닌 회원에게 이행 체크
	NOT_PENALTY_TARGET(ErrorType.BAD_REQUEST, 409, "벌칙 대상이 아니에요. 목록을 새로고침해 주세요."),
	// 채널 이름 빈 칸 (2026-12-10 PM 결정)
	CHAT_CHANNEL_NAME_REQUIRED(ErrorType.BAD_REQUEST, 400, "채널 이름을 입력해 주세요."),
	// 같은 팀 안 채널 이름 중복, 대소문자 무시 (2026-12-10 PM 결정)
	CHAT_CHANNEL_NAME_DUPLICATE(ErrorType.BAD_REQUEST, 409, "이미 있는 채널 이름이에요."),
	// 팀당 채널 50개 초과 (2026-12-10 사용자 결정)
	CHAT_CHANNEL_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 400, "채널은 50개까지 만들 수 있어요."),
	// 팀당 레포 연결 20개 초과 (2026-12-13 사용자 결정, P-07)
	TEAM_REPO_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 400, "레포는 팀당 20개까지 연결할 수 있어요."),
	// 채팅 첨부 저장소(S3)가 설정되지 않았거나 응답하지 않음 (2026-12-12 PM 결정)
	CHAT_ATTACHMENT_UNAVAILABLE(ErrorType.INTERNAL_ERROR, 503, "지금은 사진과 파일을 올릴 수 없어요. 조금 뒤에 다시 시도해 주세요."),
	// 붙일 수 없는 첨부(남의 것·다른 채널·이미 붙임·파일 없음·크기나 형식이 다름)
	CHAT_ATTACHMENT_INVALID(ErrorType.BAD_REQUEST, 400, "사진이나 파일을 확인하지 못했어요. 다시 올려 주세요."),
	// 실행 파일은 받지 않는다. 확장자는 주소를 발급할 때, 파일 앞부분은 보낼 때 본다 (2026-12-29 사용자 결정)
	CHAT_ATTACHMENT_EXECUTABLE(ErrorType.BAD_REQUEST, 400, "실행 파일은 올릴 수 없어요."),
	// 보내지 않은 업로드가 회원당 20개를 넘음 (2026-12-12 PM 결정)
	CHAT_ATTACHMENT_PENDING_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 400, "올리고 보내지 않은 것이 너무 많아요. 내일 다시 올려 주세요."),
	// 회원당 하루(KST) 업로드 총량 초과 (2026-12-12 사용자 결정, 보안 검토 M-2). 다음 자정까지 남은 초는 extensions.retryAfterSeconds
	CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED(ErrorType.BAD_REQUEST, 429, "오늘 올릴 수 있는 양을 넘었어요. 내일 다시 올려 주세요."),
	// 팀 이미지 저장소(S3)가 설정되지 않았거나 응답하지 않음 (2026-12-27 사용자 결정, 문구는 채팅 첨부와 같은 임시 문구)
	TEAM_IMAGE_UNAVAILABLE(ErrorType.INTERNAL_ERROR, 503, "지금은 이미지를 올릴 수 없어요. 잠시 뒤에 다시 시도해 주세요."),
	// 팀 이미지의 형식 · 크기 · 그림 내용이 규칙과 다름 (2026-12-27 사용자 결정, 임시 문구)
	TEAM_IMAGE_INVALID(ErrorType.BAD_REQUEST, 400, "이미지를 확인하지 못했어요. 다시 올려 주세요."),
	// 없거나 만료됐거나 이미 썼거나 내가 만들지 않은 업로드 (2026-12-27 사용자 결정, 임시 문구)
	TEAM_IMAGE_UPLOAD_EXPIRED(ErrorType.BAD_REQUEST, 400, "이미지를 올릴 수 있는 시간이 지났어요. 다시 올려 주세요."),
	// 기획서에 없는 문구(임시): 잔디 [새로고침] 10분 간격 안 (2026-12-12 사용자 결정). 남은 초는 extensions.retryAfterSeconds
	GRASS_REFRESH_TOO_SOON(ErrorType.BAD_REQUEST, 429, "잔디는 10분에 한 번 새로고침할 수 있어요. 잠시 뒤에 다시 눌러 주세요."),
	// E-32: 잔디 [새로고침]의 GitHub 조회 실패 (2026-12-12 PM 결정)
	GRASS_FETCH_FAILED(ErrorType.INTERNAL_ERROR, 502, "GitHub 잔디를 불러오지 못했어요."),
	// E-08: 잔디 [새로고침]이 GitHub 아이디 변경으로 실패 (2026-12-12 PM 결정)
	GRASS_IDENTITY_MISMATCH(ErrorType.BAD_REQUEST, 409, "GitHub 아이디가 바뀌었어요. 다시 로그인하면 잔디가 연결돼요."),
	// 회원별 1분·하루(KST) 쓰기 상한과 1분 글 검색 상한 초과 (2026-12-12·12-13·12-26 사용자 결정).
	// 남은 초는 extensions.retryAfterSeconds(하루 상한이면 다음 자정까지)
	RATE_LIMITED(ErrorType.BAD_REQUEST, 429, "요청이 너무 잦아요. 잠시 뒤에 다시 시도해 주세요."),
	// E-52
	INTERNAL_ERROR(ErrorType.INTERNAL_ERROR, 500, "잠시 문제가 생겼어요. 조금 뒤에 다시 시도해 주세요.");

	private final ErrorType graphQlType;
	private final int httpStatus;
	private final String message;

	ErrorCode(ErrorType graphQlType, int httpStatus, String message) {
		this.graphQlType = graphQlType;
		this.httpStatus = httpStatus;
		this.message = message;
	}

	public ErrorType graphQlType() {
		return graphQlType;
	}

	public int httpStatus() {
		return httpStatus;
	}

	public String message() {
		return message;
	}

	// 권한 거부를 나눈다: 비로그인(E-03) / 이용 정지 / 그 외(E-09)
	public static ErrorCode forAccessDenied(Authentication authentication) {
		if (authentication == null || authentication instanceof AnonymousAuthenticationToken
				|| !authentication.isAuthenticated()) {
			return UNAUTHENTICATED;
		}
		if (authentication.getAuthorities().stream().anyMatch(a -> Authorities.SUSPENDED.equals(a.getAuthority()))) {
			return ACCOUNT_SUSPENDED;
		}
		return FORBIDDEN;
	}

}
