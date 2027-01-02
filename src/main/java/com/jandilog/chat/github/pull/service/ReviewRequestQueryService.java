package com.jandilog.chat.github.pull.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.pull.domain.GithubPullRequest;
import com.jandilog.chat.github.pull.domain.GithubPullRequestReviewer;
import com.jandilog.chat.github.pull.dto.PullRequestPage;
import com.jandilog.chat.github.pull.dto.WaitingPullRequestResponse;
import com.jandilog.chat.github.pull.dto.WaitingPullRequestResponse.GitHubPersonResponse;
import com.jandilog.chat.github.pull.dto.WaitingPullRequestResponse.ReviewerResponse;
import com.jandilog.chat.github.pull.repository.GithubPullRequestRepository;
import com.jandilog.chat.github.pull.repository.GithubPullRequestReviewerRepository;
import com.jandilog.chat.repository.TeamRepoLinkRepository;
import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.pagination.CursorCodec;
import com.jandilog.common.pagination.PageSlice;
import com.jandilog.common.pagination.TimeIdCursor;
import com.jandilog.common.time.KstFormats;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.domain.Team;
import com.jandilog.team.dto.TeamPersonResponse;
import com.jandilog.team.repository.TeamMemberRepository;
import com.jandilog.team.repository.TeamRepository;

// 리뷰 기다리는 PR 목록 (기능명세서 12장). 지금 그 팀원만 보고, 오래 기다린 순 20개씩
@Service
@Transactional(readOnly = true)
public class ReviewRequestQueryService {

	private final GithubPullRequestRepository pullRepository;
	private final GithubPullRequestReviewerRepository reviewerRepository;
	private final TeamRepoLinkRepository linkRepository;
	private final TeamRepository teamRepository;
	private final TeamMemberRepository teamMemberRepository;
	private final MemberRepository memberRepository;
	private final ChatAccessService access;
	private final Clock clock;

	public ReviewRequestQueryService(GithubPullRequestRepository pullRepository,
			GithubPullRequestReviewerRepository reviewerRepository, TeamRepoLinkRepository linkRepository,
			TeamRepository teamRepository, TeamMemberRepository teamMemberRepository,
			MemberRepository memberRepository, ChatAccessService access, Clock clock) {
		this.pullRepository = pullRepository;
		this.reviewerRepository = reviewerRepository;
		this.linkRepository = linkRepository;
		this.teamRepository = teamRepository;
		this.teamMemberRepository = teamMemberRepository;
		this.memberRepository = memberRepository;
		this.access = access;
		this.clock = clock;
	}

	public PullRequestPage ofTeam(long memberId, long teamId, String cursor) {
		TimeIdCursor after = TimeIdCursor.parse(cursor);
		access.requireCurrentMember(teamId, memberId);
		List<TeamRepoLink> links = linkRepository.findByTeamIdOrderByIdAsc(teamId);
		if (links.isEmpty()) {
			return page(List.of(), null, links);
		}
		List<Long> linkIds = links.stream().map(TeamRepoLink::getId).toList();
		PageSlice<GithubPullRequest> slice = PageSlice.of(
				pullRepository.findWaiting(linkIds, seenAfter(), after.time(), after.id(), fetchSize()),
				pull -> new TimeIdCursor(pull.getWaitingSince(), pull.getId()).encode());
		return page(toResponses(slice.rows()), slice.nextCursor(), links);
	}

	// 내가 지금 속한 모든 팀에서 나에게 부탁한 것, 나에게 부탁한 시각 순
	public PullRequestPage mine(long memberId, String cursor) {
		TimeIdCursor after = TimeIdCursor.parse(cursor);
		PageSlice<GithubPullRequestReviewer> slice = PageSlice.of(
				reviewerRepository.findMine(memberId, githubIdOf(memberId), seenAfter(), after.time(), after.id(),
						fetchSize()),
				row -> new TimeIdCursor(row.getRequestedAt(), row.getId()).encode());
		List<Long> pullIds = slice.rows().stream().map(GithubPullRequestReviewer::getPullRequestId).toList();
		Map<Long, GithubPullRequest> pulls = pullRepository.findAllById(pullIds).stream()
				.collect(Collectors.toMap(GithubPullRequest::getId, Function.identity()));
		return page(toResponses(pullIds.stream().map(pulls::get).toList()), slice.nextCursor(),
				linkRepository.findOfCurrentTeams(memberId));
	}

	private static PullRequestPage page(List<WaitingPullRequestResponse> items, String nextCursor,
			List<TeamRepoLink> links) {
		return new PullRequestPage(items, nextCursor, !links.isEmpty(),
				links.stream().anyMatch(link -> link.getPullRequestSeenAt() != null));
	}

	public long countMine(long memberId) {
		return reviewerRepository.countMine(memberId, githubIdOf(memberId), seenAfter());
	}

	private List<WaitingPullRequestResponse> toResponses(List<GithubPullRequest> pulls) {
		if (pulls.isEmpty()) {
			return List.of();
		}
		Map<Long, List<GithubPullRequestReviewer>> reviewers = reviewerRepository
				.findByPullRequestIdInOrderByIdAsc(pulls.stream().map(GithubPullRequest::getId).toList()).stream()
				.collect(Collectors.groupingBy(GithubPullRequestReviewer::getPullRequestId));
		Map<Long, TeamRepoLink> links = linkRepository
				.findAllById(pulls.stream().map(GithubPullRequest::getLinkId).distinct().toList()).stream()
				.collect(Collectors.toMap(TeamRepoLink::getId, Function.identity()));
		Set<Long> teamIds = links.values().stream().map(TeamRepoLink::getTeamId).collect(Collectors.toSet());
		Map<Long, String> teamNames = teamRepository.findByIdIn(teamIds).stream()
				.collect(Collectors.toMap(Team::getId, Team::getName));
		People people = people(pulls, reviewers, teamIds);
		LocalDateTime overdueBefore = LocalDateTime.now(clock).minus(PullRequestLinks.OVERDUE);
		return pulls.stream().map(pull -> {
			TeamRepoLink link = links.get(pull.getLinkId());
			long teamId = link.getTeamId();
			List<ReviewerResponse> waiting = reviewers.getOrDefault(pull.getId(), List.of()).stream()
					.map(row -> new ReviewerResponse(
							row.isGithubTeam() ? null : people.of(teamId, row.getGithubId(), row.getName()),
							row.isGithubTeam() ? row.getName() : null, KstFormats.of(row.getRequestedAt()),
							!row.getRequestedAt().isAfter(overdueBefore)))
					.toList();
			return new WaitingPullRequestResponse(pull.getId().toString(), Long.toString(teamId),
					teamNames.get(teamId), link.getRepoFullName(), pull.getNumber(), pull.getTitle(),
					PullRequestLinks.url(link, pull),
					people.of(teamId, pull.getAuthorGithubId(), pull.getAuthorLogin()),
					KstFormats.of(pull.getWaitingSince()), !pull.getWaitingSince().isAfter(overdueBefore), waiting);
		}).toList();
	}

	// GitHub id가 같은 이용 중인 회원과, 그 회원이 지금 속한 팀
	private record People(Map<Long, Member> byGithubId, Set<String> memberships) {

		GitHubPersonResponse of(long teamId, long githubId, String login) {
			Member member = byGithubId.get(githubId);
			boolean teammate = member != null && memberships.contains(teamId + ":" + member.getId());
			return new GitHubPersonResponse(login, teammate ? TeamPersonResponse.from(member) : null);
		}

	}

	private People people(List<GithubPullRequest> pulls, Map<Long, List<GithubPullRequestReviewer>> reviewers,
			Set<Long> teamIds) {
		Set<Long> githubIds = new HashSet<>();
		pulls.forEach(pull -> githubIds.add(pull.getAuthorGithubId()));
		reviewers.values().forEach(rows -> rows.stream().filter(row -> !row.isGithubTeam())
				.forEach(row -> githubIds.add(row.getGithubId())));
		Map<Long, Member> members = memberRepository.findByStatusAndGithubIdIn(MemberStatus.ACTIVE, githubIds).stream()
				.collect(Collectors.toMap(Member::getGithubId, Function.identity()));
		if (members.isEmpty()) {
			return new People(Map.of(), Set.of());
		}
		Set<String> memberships = teamMemberRepository
				.findByTeamIdInAndMemberIdInAndLeftAtIsNull(teamIds,
						members.values().stream().map(Member::getId).toList())
				.stream().map(row -> row.getTeamId() + ":" + row.getMemberId()).collect(Collectors.toSet());
		return new People(members, memberships);
	}

	private long githubIdOf(long memberId) {
		return memberRepository.findById(memberId).map(Member::getGithubId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	private LocalDateTime seenAfter() {
		return LocalDateTime.now(clock).minus(PullRequestLinks.KEEP);
	}

	// 다음 페이지가 있는지 알기 위해 한 건 더 읽는다
	private static Pageable fetchSize() {
		return PageRequest.of(0, CursorCodec.PAGE_SIZE + 1);
	}

}
