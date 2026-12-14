package com.jandilog.profile.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.profile.dto.ActivityLog;
import com.jandilog.profile.dto.ActivityPeriod;
import com.jandilog.profile.service.ActivityLogService;

// 활동 내역 그래프 (기능명세서 8장). 홈은 내 것, 프로필은 그 회원 것을 본다
@Controller
public class ActivityLogController {

	private final ActivityLogService activityLogService;

	public ActivityLogController(ActivityLogService activityLogService) {
		this.activityLogService = activityLogService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ActivityLog myActivityLog(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument ActivityPeriod period) {
		return activityLogService.mine(member.id(), period);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ActivityLog memberActivityLog(@AuthenticationPrincipal AuthenticatedMember viewer,
			@Argument String memberId, @Argument ActivityPeriod period) {
		return activityLogService.of(viewer.id(), memberId, period);
	}

}
