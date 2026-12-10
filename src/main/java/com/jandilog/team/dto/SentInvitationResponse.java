package com.jandilog.team.dto;

// TM-06 보낸 초대 한 건(대기 중). invitedBy는 보낸 팀장 또는 시스템 관리자 (Q-20)
public record SentInvitationResponse(Long id, TeamPersonResponse invitee, TeamPersonResponse invitedBy,
		String createdAt) {
}
