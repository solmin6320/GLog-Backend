package com.jandilog.profile.graphql;

import java.util.List;
import java.util.Map;

import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.BatchMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;

import com.jandilog.common.pagination.CursorPage;
import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.profile.dto.ProfileGrass;
import com.jandilog.profile.dto.ProfileGrassStatus;
import com.jandilog.profile.dto.ProfileJudgmentWeek;
import com.jandilog.profile.dto.ProfileTeam;
import com.jandilog.profile.dto.ProfileTeamWarnings;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.profile.dto.ProfileWarning;
import com.jandilog.profile.github.GitHubProfileService;
import com.jandilog.profile.github.ProfileGitHub;
import com.jandilog.profile.service.ProfileJudgmentHistoryService;
import com.jandilog.profile.service.ProfileService;
import com.jandilog.profile.service.ProfileTeamCardService;
import com.jandilog.profile.service.ProfileTeamWarningService;
import com.jandilog.team.board.dto.TeamWeekSummaryResponse;
import com.jandilog.team.dto.ProfileInviteOptionResponse;
import com.jandilog.team.service.TeamInviteOptionService;

// 프로필 조회 (PR-01, 기능명세서 8장). 사진은 GitHub 프로필 사진만 쓴다(로그인 때 갱신, 업로드 없음).
// 잔디 · 경고 · 팀별 경고 · 활동 수 · 판정 이력 · 소속 팀은 요청한 필드만 계산하도록 SchemaMapping으로 나눴다
@Controller
public class ProfileController {

	private final ProfileService profileService;
	private final ProfileJudgmentHistoryService judgmentHistoryService;
	private final ProfileTeamWarningService teamWarningService;
	private final TeamInviteOptionService inviteOptionService;
	private final GitHubProfileService gitHubProfileService;
	private final ProfileTeamCardService teamCardService;

	public ProfileController(ProfileService profileService, ProfileJudgmentHistoryService judgmentHistoryService,
			ProfileTeamWarningService teamWarningService, TeamInviteOptionService inviteOptionService,
			GitHubProfileService gitHubProfileService, ProfileTeamCardService teamCardService) {
		this.profileService = profileService;
		this.judgmentHistoryService = judgmentHistoryService;
		this.teamWarningService = teamWarningService;
		this.inviteOptionService = inviteOptionService;
		this.gitHubProfileService = gitHubProfileService;
		this.teamCardService = teamCardService;
	}

	@QueryMapping
	@PreAuthorize("hasRole('MEMBER')")
	public ProfileView profile(@AuthenticationPrincipal AuthenticatedMember viewer, @Argument String memberId) {
		return profileService.view(viewer.id(), memberId);
	}

	@SchemaMapping(typeName = "Profile", field = "postCount")
	public int postCount(ProfileView profile) {
		return profileService.postCount(profile.id());
	}

	@SchemaMapping(typeName = "Profile", field = "commentCount")
	public int commentCount(ProfileView profile) {
		return profileService.commentCount(profile.id());
	}

	@SchemaMapping(typeName = "Profile", field = "grass")
	public ProfileGrass grass(ProfileView profile) {
		return profileService.grass(profile);
	}

	@SchemaMapping(typeName = "Profile", field = "grassStatus")
	public ProfileGrassStatus grassStatus(ProfileView profile) {
		return profileService.grassStatus(profile);
	}

	@SchemaMapping(typeName = "Profile", field = "grassRefreshing")
	public boolean grassRefreshing(ProfileView profile) {
		return profileService.grassRefreshing(profile);
	}

	// GitHub 공개 레포·고정 레포·조직·Projects. 캐시가 없으면 한 번 불러온다
	@SchemaMapping(typeName = "Profile", field = "github")
	public ProfileGitHub github(ProfileView profile) {
		return gitHubProfileService.view(profile);
	}

	@SchemaMapping(typeName = "Profile", field = "warning")
	public ProfileWarning warning(ProfileView profile) {
		return profileService.warning(profile.id());
	}

	@SchemaMapping(typeName = "Profile", field = "teamWarnings")
	public ProfileTeamWarnings teamWarnings(ProfileView profile) {
		return teamWarningService.teamWarnings(profile.id());
	}

	@SchemaMapping(typeName = "Profile", field = "judgmentHistory")
	public CursorPage<ProfileJudgmentWeek> judgmentHistory(ProfileView profile, @Argument String after) {
		return judgmentHistoryService.history(profile.id(), after);
	}

	// 남의 프로필에서 내 팀마다의 초대 상태. 내 프로필이면 null
	@SchemaMapping(typeName = "Profile", field = "inviteOptions")
	public List<ProfileInviteOptionResponse> inviteOptions(ProfileView profile,
			@AuthenticationPrincipal AuthenticatedMember viewer) {
		return inviteOptionService.options(viewer.id(), profile.id());
	}

	@SchemaMapping(typeName = "Profile", field = "teams")
	public List<ProfileTeam> teams(ProfileView profile) {
		return profileService.publicTeams(profile.id());
	}

	@BatchMapping(typeName = "ProfileTeam", field = "memberCount")
	public Map<ProfileTeam, Integer> teamMemberCount(List<ProfileTeam> teams) {
		return teamCardService.memberCounts(teams);
	}

	@BatchMapping(typeName = "ProfileTeam", field = "weekSummary")
	public Map<ProfileTeam, TeamWeekSummaryResponse> teamWeekSummary(List<ProfileTeam> teams) {
		return teamCardService.weekSummaries(teams);
	}

}
