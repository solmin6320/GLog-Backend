package com.jandilog.judgment.graphql;

import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.judgment.dto.GrassRefreshResult;
import com.jandilog.judgment.service.GrassManualRefreshService;

// 잔디 [새로고침] (2026-12-12 사용자 결정). 본인 것만, 10분에 한 번
@Controller
public class GrassRefreshController {

	private final GrassManualRefreshService refreshService;

	public GrassRefreshController(GrassManualRefreshService refreshService) {
		this.refreshService = refreshService;
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public GrassRefreshResult refreshMyGrass(@AuthenticationPrincipal AuthenticatedMember member) {
		return refreshService.refreshMine(member.id());
	}

}
