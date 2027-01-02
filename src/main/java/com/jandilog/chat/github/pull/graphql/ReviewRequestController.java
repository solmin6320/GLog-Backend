package com.jandilog.chat.github.pull.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.github.pull.dto.WaitingPullRequestResponse;
import com.jandilog.chat.github.pull.service.ReviewRequestQueryService;
import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;

// 리뷰 기다리는 PR (기능명세서 12장)
@Controller
public class ReviewRequestController {

	private final ReviewRequestQueryService queryService;

	public ReviewRequestController(ReviewRequestQueryService queryService) {
		this.queryService = queryService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<WaitingPullRequestResponse> teamReviewRequests(
			@AuthenticationPrincipal AuthenticatedMember member, @Argument String teamId, @Argument String after) {
		return queryService.ofTeam(member.id(), InputRules.id(teamId), after);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public CursorPage<WaitingPullRequestResponse> myReviewRequests(
			@AuthenticationPrincipal AuthenticatedMember member, @Argument String after) {
		return queryService.mine(member.id(), after);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public long myReviewRequestCount(@AuthenticationPrincipal AuthenticatedMember member) {
		return queryService.countMine(member.id());
	}

}
