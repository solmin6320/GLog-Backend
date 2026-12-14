package com.jandilog.team.service;

// 팀장이 바뀜(직접 위임·팀장 나가기 자동 넘김). 커밋 뒤 새 팀장에게 '팀장이 됐어요' 알림을 보낸다 (기능명세서 2장, 2026-12-14)
public record TeamLeaderAssignedEvent(long teamId, long newLeaderId) {
}
