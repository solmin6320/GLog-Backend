package com.jandilog.team.dto;

// 바꿀 값만 채운다. null은 그대로 두고, 설명은 빈 글자면 지운다 (기능명세서 2장 팀 정보 수정)
public record UpdateTeamInput(String name, String description, Boolean isPublic) {

	public static UpdateTeamInput visibility(boolean isPublic) {
		return new UpdateTeamInput(null, null, isPublic);
	}

}
