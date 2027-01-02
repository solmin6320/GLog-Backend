package com.jandilog.chat.github.graphql;

import java.util.List;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.chat.domain.RepoNewsKind;
import com.jandilog.chat.github.dto.TeamRepoLinkResponse;
import com.jandilog.chat.github.service.TeamRepoLinkService;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;

// 레포 연결 관리 (기능명세서 12장). 팀장 검사는 서비스가 팀을 읽어서 한다
@Controller
public class TeamRepoLinkController {

	private final TeamRepoLinkService linkService;

	public TeamRepoLinkController(TeamRepoLinkService linkService) {
		this.linkService = linkService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public List<TeamRepoLinkResponse> teamRepoLinks(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId) {
		return linkService.list(member.id(), InputRules.id(teamId));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamRepoLinkResponse linkTeamRepo(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId, @Argument String repoFullName, @Argument String channelId) {
		return linkService.link(member.id(), InputRules.id(teamId), repoFullName, InputRules.id(channelId));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamRepoLinkResponse changeTeamRepoChannel(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String linkId, @Argument String channelId) {
		return linkService.changeChannel(member.id(), InputRules.id(linkId), InputRules.id(channelId));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamRepoLinkResponse changeTeamRepoNews(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String linkId, @Argument List<RepoNewsKind> newsKinds) {
		return linkService.changeNews(member.id(), InputRules.id(linkId), newsKinds);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamRepoLinkResponse regenerateTeamRepoSecret(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String linkId) {
		return linkService.regenerateSecret(member.id(), InputRules.id(linkId));
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public boolean unlinkTeamRepo(@AuthenticationPrincipal AuthenticatedMember member, @Argument String linkId) {
		linkService.unlink(member.id(), InputRules.id(linkId));
		return true;
	}

	// 팀당 레포 연결 상한. 팀을 볼 수 있는 사람 누구에게나 같은 값
	@SchemaMapping(typeName = "Team", field = "repoLinkLimit")
	public int repoLinkLimit() {
		return TeamRepoLinkService.LINK_LIMIT;
	}

}
