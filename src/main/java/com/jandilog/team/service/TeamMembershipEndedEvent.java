package com.jandilog.team.service;

import java.util.Set;

// 팀 탈퇴·추방·팀 삭제로 소속이 끝난 회원. 커밋 뒤 채팅 웹소켓 세션을 닫는 데 쓴다 (DB명세서 4-7)
public record TeamMembershipEndedEvent(long teamId, Set<Long> memberIds) {

	public TeamMembershipEndedEvent {
		memberIds = Set.copyOf(memberIds);
	}

}
