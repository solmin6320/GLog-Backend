package com.jandilog.team.dto;

// TM-04 받은 초대 한 건. 비공개 팀이어도 초대받은 당사자에게는 실제 팀 이름을 보여준다.
// inviter는 그 팀의 현재 팀장(프론트가 invitedBy로 옮길 때까지 둔다), invitedBy는 실제로 보낸 사람이다 (Q-20)
public record ReceivedInvitationResponse(Long id, Long teamId, String teamName, TeamPersonResponse inviter,
		TeamPersonResponse invitedBy, String createdAt) {
}
