package com.jandilog.team.board.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.post.domain.Post;
import com.jandilog.post.dto.BoardAuthor;
import com.jandilog.post.service.BoardAuthorService;
import com.jandilog.team.board.domain.MemberWeek;
import com.jandilog.team.board.domain.TeamBoardStatus;
import com.jandilog.team.board.dto.TeamBoardDayResponse;
import com.jandilog.team.board.dto.TeamBoardMemberResponse;
import com.jandilog.team.board.dto.TeamBoardPostResponse;
import com.jandilog.team.board.dto.TeamBoardResponse;
import com.jandilog.team.board.dto.TeamWeekSummaryResponse;
import com.jandilog.team.board.repository.BoardMemberRow;
import com.jandilog.team.board.repository.TeamBoardPostRepository;
import com.jandilog.team.board.repository.TeamBoardRepository;
import com.jandilog.team.board.repository.WarningWeek;
import com.jandilog.team.domain.Team;
import com.jandilog.team.service.TeamAccessService;
import com.jandilog.warning.domain.WarningRecalcResult;
import com.jandilog.warning.service.WarningRecalculationService;

// 팀 현황판(TM-05)과 내 팀 목록의 이번 주 요약(TM-01 ⑧). 기능명세서 2장 팀 현황판.
// 이번 주(월~일, KST) 값만 다룬다. 잔디는 캐시를 그대로 보여주고, 현황판을 볼 때 1시간보다 오래된 것은 뒤에서 갱신을 맡긴다. 기록글 수·경고 수는 조회할 때 읽는다
@Service
public class TeamBoardService {

	// 화면설계서 TM-05 ⑦: 이 팀에 연결된 글 최신 5건 (제안)
	static final int RECENT_POST_LIMIT = 5;

	private final TeamAccessService access;
	private final TeamBoardRepository repository;
	private final TeamBoardPostRepository postRepository;
	private final MemberWeekService memberWeekService;
	private final WarningRecalculationService warningService;
	private final BoardAuthorService authorService;
	private final GrassAutoRefreshService grassAutoRefreshService;
	private final Clock clock;

	public TeamBoardService(TeamAccessService access, TeamBoardRepository repository,
			TeamBoardPostRepository postRepository, MemberWeekService memberWeekService,
			WarningRecalculationService warningService, BoardAuthorService authorService,
			GrassAutoRefreshService grassAutoRefreshService, Clock clock) {
		this.access = access;
		this.repository = repository;
		this.postRepository = postRepository;
		this.memberWeekService = memberWeekService;
		this.warningService = warningService;
		this.authorService = authorService;
		this.grassAutoRefreshService = grassAutoRefreshService;
		this.clock = clock;
	}

	// 공개 팀은 회원 누구나, 비공개 팀은 현재 팀원·팀장과 시스템 관리자만 (그 밖은 E-09). 없거나 삭제된 팀은 E-53
	@Transactional(readOnly = true)
	public TeamBoardResponse teamBoard(long viewerId, long teamId) {
		Team team = access.requireAlive(teamId);
		if (access.requireBoardViewer(team, viewerId)) {
			access.logAdminUse("팀 현황판 조회", viewerId, teamId, null);
		}
		LocalDate weekStart = currentWeekStart();

		List<BoardMemberRow> rows = leaderFirst(repository.findCurrentMembers(List.of(teamId)), team);
		Map<Long, MemberWeek> weeks = memberWeekService.load(subjects(rows), weekStart);
		// 팀원마다 읽은 잔디 캐시가 1시간보다 오래됐거나 없으면 뒤에서 갱신을 맡긴다(응답은 지금 캐시)
		weeks.forEach((memberId, week) -> {
			if (week.grassFetchedAt() == null) {
				grassAutoRefreshService.offerMissing(memberId);
			}
			else {
				grassAutoRefreshService.offer(memberId, week.grassFetchedAt());
			}
		});
		Map<Long, Integer> warnings = teamWarningCounts(teamId, rows);

		List<TeamBoardMemberResponse> members = new ArrayList<>();
		for (BoardMemberRow row : rows) {
			members.add(memberResponse(row, viewerId, weeks.get(row.memberId()), warnings.get(row.memberId())));
		}
		return new TeamBoardResponse(team.getName(), team.getDescription(), team.isPublic(),
				team.getImageToken(), weekStart.toString(), weekStart.plusDays(6).toString(),
				grassFetchedAt(weeks.values()), weeks.values().stream().anyMatch(w -> w.verifiedDays() == null),
				members, recentPosts(teamId));
	}

	// 팀들의 이번 주 통과·미달·아직·제외 인원. 현황판 행의 상태와 같은 값으로 센다. 팀 목록 전체를 쿼리 몇 번으로 센다. 호출하는 쪽이 팀 열람 권한을 이미 확인한 팀만 넘긴다
	@Transactional(readOnly = true)
	public Map<Long, TeamWeekSummaryResponse> weekSummaries(Collection<Long> teamIds) {
		LocalDate weekStart = currentWeekStart();
		List<BoardMemberRow> rows = repository.findCurrentMembers(teamIds.stream().distinct().toList());
		Map<Long, MemberWeek> weeks = memberWeekService.load(subjects(rows), weekStart);

		Map<Long, StatusCount> tally = new HashMap<>();
		for (BoardMemberRow row : rows) {
			tally.computeIfAbsent(row.teamId(), id -> new StatusCount()).add(weeks.get(row.memberId()).status());
		}
		Map<Long, TeamWeekSummaryResponse> result = new HashMap<>();
		for (Long teamId : teamIds) {
			StatusCount count = tally.getOrDefault(teamId, new StatusCount());
			result.put(teamId,
					new TeamWeekSummaryResponse(weekStart.toString(), count.pass, count.fail, count.notYet,
							count.excluded));
		}
		return result;
	}

	private static TeamBoardMemberResponse memberResponse(BoardMemberRow row, long viewerId, MemberWeek week,
			Integer warningCount) {
		return new TeamBoardMemberResponse(row.memberId(), row.nickname(), row.githubLogin(), row.profileImageUrl(),
				row.memberId() == viewerId, week.days().stream().map(TeamBoardDayResponse::from).toList(),
				week.verifiedDays(), week.recordCount(), warningCount, week.status());
	}

	// 팀 하나의 이번 주 통과·미달·아직·제외 인원
	private static final class StatusCount {

		private int pass;
		private int fail;
		private int notYet;
		private int excluded;

		void add(TeamBoardStatus status) {
			switch (status) {
				case PASS -> pass++;
				case FAIL -> fail++;
				case NOT_YET -> notYet++;
				case EXCLUDED -> excluded++;
			}
		}

	}

	private LocalDate currentWeekStart() {
		return JudgmentWeek.thisMonday(clock);
	}

	// 팀장이 맨 앞, 나머지는 참가한 순서. 팀원 목록(teamMembers)과 같은 순서다
	private static List<BoardMemberRow> leaderFirst(List<BoardMemberRow> rows, Team team) {
		return rows.stream().sorted(Comparator.comparing((BoardMemberRow row) -> !team.isLeader(row.memberId())))
				.toList();
	}

	// 같은 회원이 여러 팀에 있어도 한 번만 계산하도록 회원 단위로 모은다
	private static List<MemberWeekService.Subject> subjects(List<BoardMemberRow> rows) {
		Map<Long, Set<Long>> teamsByMember = new LinkedHashMap<>();
		Map<Long, BoardMemberRow> firstRow = new HashMap<>();
		for (BoardMemberRow row : rows) {
			teamsByMember.computeIfAbsent(row.memberId(), id -> new HashSet<>()).add(row.teamId());
			firstRow.putIfAbsent(row.memberId(), row);
		}
		List<MemberWeekService.Subject> subjects = new ArrayList<>();
		teamsByMember.forEach((memberId, teamIds) -> subjects.add(
				new MemberWeekService.Subject(memberId, firstRow.get(memberId).firstTeamJoinedAt(), teamIds)));
		return subjects;
	}

	// 이 팀 카테고리가 붙은 경고 중 지금 살아 있고 차감되지 않은 것만 센다 (기능명세서 2장·6장).
	// 차감·이행 기준선은 경고 재계산과 같은 값을 쓰므로 내 경고 요약과 어긋나지 않는다.
	// 판정 보류가 남은 회원은 재계산을 미루므로 알 수 없어 null이다 (Q-03)
	private Map<Long, Integer> teamWarningCounts(long teamId, List<BoardMemberRow> rows) {
		List<Long> memberIds = rows.stream().map(BoardMemberRow::memberId).toList();
		Set<WarningWeek> teamWarnings = new HashSet<>(repository.findTeamWarnings(teamId, memberIds));
		Map<Long, WarningRecalcResult> states = warningService.calculateAll(memberIds);
		Map<Long, Integer> counts = new HashMap<>();
		for (Long memberId : memberIds) {
			if (states.get(memberId) instanceof WarningRecalcResult.Calculated state) {
				counts.put(memberId, (int) state.activeWarningWeeks().stream()
						.filter(week -> teamWarnings.contains(new WarningWeek(memberId, week))).count());
			}
			else {
				counts.put(memberId, null);
			}
		}
		return counts;
	}

	// 가장 오래된 캐시의 갱신 시각. "오늘 오전 6시 기준" 표기에 쓴다
	private static String grassFetchedAt(Collection<MemberWeek> weeks) {
		return weeks.stream().map(MemberWeek::grassFetchedAt).filter(Objects::nonNull).min(Comparator.naturalOrder())
				.map(DateTimeFormatter.ISO_LOCAL_DATE_TIME::format).orElse(null);
	}

	private List<TeamBoardPostResponse> recentPosts(long teamId) {
		List<Post> posts = postRepository.findLatestLinked(teamId, RECENT_POST_LIMIT);
		Map<Long, BoardAuthor> authors = authorService
				.findByIds(posts.stream().map(Post::getAuthorId).distinct().toList());
		List<TeamBoardPostResponse> result = new ArrayList<>();
		for (Post post : posts) {
			BoardAuthor author = authors.get(post.getAuthorId());
			if (author != null) {
				result.add(new TeamBoardPostResponse(post.getId().toHexString(), post.getType(), post.getTitle(), author,
						KstFormats.of(post.getCreatedAt()), post.isRecord()));
			}
		}
		return result;
	}

}
