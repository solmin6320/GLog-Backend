package com.jandilog.profile.dto;

import com.jandilog.member.domain.Member;

// 프로필 화면의 회원 기본 정보 (PR-01 ①~⑤). 게시글 수 · 댓글 수 · 잔디 · 경고 · 소속 팀은 요청한 필드만 따로 채운다.
// grassRefresh는 이 응답의 잔디 자동 갱신 결정이고 화면에 내지 않는다.
// profileImageUrl이 null이면 기본 이미지다. isMine은 [GitHub에서 바꾸기] · 관리자 메뉴 버튼 노출 판단에 쓴다
public record ProfileView(Long id, String nickname, String githubLogin, String profileImageUrl, boolean isMine,
		GrassRefreshDecision grassRefresh) {

	public ProfileView(Long id, String nickname, String githubLogin, String profileImageUrl, boolean isMine) {
		this(id, nickname, githubLogin, profileImageUrl, isMine, new GrassRefreshDecision());
	}

	public static ProfileView of(Member member, long viewerId) {
		return new ProfileView(member.getId(), member.getNickname(), member.getGithubLogin(),
				member.getProfileImageUrl(), member.getId() == viewerId);
	}

}
