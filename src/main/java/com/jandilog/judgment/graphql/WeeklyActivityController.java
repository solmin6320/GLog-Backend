package com.jandilog.judgment.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.judgment.dto.JudgmentHistoryItem;
import com.jandilog.judgment.dto.WeeklyActivityResponse;
import com.jandilog.judgment.service.GrassViewFillService;
import com.jandilog.judgment.service.WeeklyActivityService;

// 내 주간 활동·지난 판정 (기능명세서 5장, 홈·AC-01). 본인 것만 조회한다.
// 이번 주를 볼 때 잔디 캐시가 없으면 조회 트랜잭션에 들어가기 전에 한 번 채운다 (2026-12-05 PM 결정 D-a·D-e)
@Controller
public class WeeklyActivityController {

	private final WeeklyActivityService activityService;
	private final GrassViewFillService grassViewFillService;

	public WeeklyActivityController(WeeklyActivityService activityService, GrassViewFillService grassViewFillService) {
		this.activityService = activityService;
		this.grassViewFillService = grassViewFillService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public WeeklyActivityResponse myWeeklyActivity(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String weekStart) {
		grassViewFillService.fillOwnWeek(member.id(), weekStart);
		return activityService.myWeeklyActivity(member.id(), weekStart);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<JudgmentHistoryItem> myJudgmentHistory(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String after) {
		return activityService.history(member.id(), after);
	}

}
