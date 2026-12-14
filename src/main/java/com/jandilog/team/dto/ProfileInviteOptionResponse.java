package com.jandilog.team.dto;

// 남의 프로필 [팀에 초대]·[초대 취소]에 쓰는 내 팀 하나의 초대 상태 (기능명세서 8장)
public record ProfileInviteOptionResponse(Long teamId, String teamName, boolean invited, Long myInvitationId) {
}
