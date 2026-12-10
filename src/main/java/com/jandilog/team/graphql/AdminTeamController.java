package com.jandilog.team.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.team.dto.AdminTeamResponse;
import com.jandilog.team.service.AdminTeamListService;

// 시스템 관리자의 전체 팀 목록 (Q-18). 팀 안 화면은 기존 팀 API의 관리자 권한을 쓴다
@Controller
public class AdminTeamController {

	private final AdminTeamListService listService;

	public AdminTeamController(AdminTeamListService listService) {
		this.listService = listService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('ADMIN')")
	public CursorPage<AdminTeamResponse> adminTeams(@Argument String after) {
		return listService.list(after);
	}

}
