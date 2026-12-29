package com.jandilog.post.dto;

import com.fasterxml.jackson.annotation.JsonFormat;

import com.jandilog.member.domain.Member;

// 글·댓글에 붙는 작성자 표시 정보. 웹소켓으로 나갈 때도 id는 GraphQL처럼 문자열이다
public record BoardAuthor(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, String nickname,
		String profileImageUrl) {

	public static BoardAuthor from(Member member) {
		return new BoardAuthor(member.getId(), member.getNickname(), member.getProfileImageUrl());
	}

}
