package com.jandilog.team.dto;

import com.jandilog.team.domain.Team;

// 관리자 전체 팀 목록 한 줄 (Q-18). 비공개 팀도 실제 이름
public record AdminTeamResponse(Long id, String name, TeamPersonResponse leader, int memberCount, boolean isPublic,
		String createdAt) {

	public static AdminTeamResponse of(Team team, TeamPersonResponse leader, int memberCount) {
		return new AdminTeamResponse(team.getId(), team.getName(), leader, memberCount, team.isPublic(),
				TeamTimes.format(team.getCreatedAt()));
	}

}
