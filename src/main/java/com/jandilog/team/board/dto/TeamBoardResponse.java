package com.jandilog.team.board.dto;

import java.util.List;

// GraphQL TeamBoard 타입 (TM-05). grassFetchedAt은 팀원 잔디 캐시 중 가장 오래된 갱신 시각이다.
// 팀 이름·소개·공개 여부는 팀 헤더용이다 (Q-18, 2026-12-10).
// imageToken은 스키마에 내지 않고 imageUrl을 만드는 데 쓴다
public record TeamBoardResponse(
		String teamName,
		String teamDescription,
		boolean teamIsPublic,
		String imageToken,
		String weekStart,
		String weekEnd,
		String grassFetchedAt,
		boolean grassNotLoaded,
		List<TeamBoardMemberResponse> members,
		List<TeamBoardPostResponse> recentPosts) {
}
