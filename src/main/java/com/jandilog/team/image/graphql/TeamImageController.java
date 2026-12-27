package com.jandilog.team.image.graphql;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.profile.dto.ProfileTeam;
import com.jandilog.team.board.dto.TeamBoardResponse;
import com.jandilog.team.dto.TeamResponse;
import com.jandilog.team.image.config.TeamImageProperties;
import com.jandilog.team.image.dto.TeamImageUploadView;
import com.jandilog.team.image.service.TeamImageService;
import com.jandilog.team.service.TeamAccessService;

// 팀 이미지 (기능명세서 2장). 팀장 · 시스템 관리자 검사는 서비스가 팀을 읽어서 한다.
// 주소는 그 팀을 볼 수 있는 응답(Team · TeamBoard · ProfileTeam)에만 싣는다
@Controller
public class TeamImageController {

	private final TeamImageService imageService;
	private final TeamImageProperties properties;

	public TeamImageController(TeamImageService imageService, TeamImageProperties properties) {
		this.imageService = imageService;
		this.properties = properties;
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamImageUploadView createTeamImageUpload(@AuthenticationPrincipal AuthenticatedMember member,
			@Argument String teamId, @Argument String contentType, @Argument int size) {
		return imageService.createUpload(member.id(), TeamAccessService.parseTeamId(teamId), contentType, size);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamResponse setTeamImage(@AuthenticationPrincipal AuthenticatedMember member, @Argument String teamId,
			@Argument String uploadId) {
		return imageService.setImage(member.id(), TeamAccessService.parseTeamId(teamId), uploadId);
	}

	@MutationMapping
	@PreAuthorize("hasRole('MEMBER')")
	public TeamResponse removeTeamImage(@AuthenticationPrincipal AuthenticatedMember member, @Argument String teamId) {
		return imageService.removeImage(member.id(), TeamAccessService.parseTeamId(teamId));
	}

	@SchemaMapping(typeName = "Team", field = "imageUrl")
	public String teamImageUrl(TeamResponse team) {
		return properties.imageUrl(team.imageToken());
	}

	@SchemaMapping(typeName = "TeamBoard", field = "imageUrl")
	public String boardImageUrl(TeamBoardResponse board) {
		return properties.imageUrl(board.imageToken());
	}

	@SchemaMapping(typeName = "ProfileTeam", field = "imageUrl")
	public String profileTeamImageUrl(ProfileTeam team) {
		return properties.imageUrl(team.imageToken());
	}

}
