package com.jandilog.member.graphql;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

import com.jandilog.member.dto.GithubMemberResponse;
import com.jandilog.member.service.MemberSearchService;
import com.jandilog.team.dto.TeamPersonResponse;

// 헤더 회원 검색 (기능명세서 8장). ACTIVE 회원만 부른다. 빈도 제한은 따로 두지 않는다 (2026-12-14 사용자 결정)
@Controller
public class MemberSearchController {

	private final MemberSearchService searchService;

	public MemberSearchController(MemberSearchService searchService) {
		this.searchService = searchService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public List<TeamPersonResponse> searchMembers(@Argument String query, @Argument Integer first) {
		return searchService.search(query, first);
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public List<GithubMemberResponse> membersByGithubIds(@Argument List<String> githubIds) {
		return searchService.findByGithubIds(githubIds);
	}

}
