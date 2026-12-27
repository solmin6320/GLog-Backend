package com.jandilog.team.board;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import tools.jackson.databind.JsonNode;
import com.jandilog.post.domain.PostType;
import com.jandilog.team.dto.UpdateTeamInput;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

import jakarta.persistence.EntityManagerFactory;

// 프로필 소속 팀 카드(기능명세서 8장): 설명 · 팀원 수 · 팀장 여부 · 이번 주 요약. 공개 팀 값만 나오고 팀 수만큼 쿼리가 늘지 않는다.
// 이번 주는 2026-12-07(월)~12-13(일), 시각은 12-09(수). 잔디 호출이 없는지는 바탕 클래스가 끝에 확인한다
class ProfileTeamCardIntegrationTest extends TeamBoardTestBase {

	private static final LocalDate MON = LocalDate.of(2026, 12, 7);
	private static final String CARDS = """
			query($id: ID!) {
			  profile(memberId: $id) {
			    teams {
			      id name description memberCount isLeader
			      weekSummary { weekStart passCount failCount notYetCount excludedCount }
			    }
			  }
			}
			""";

	@Autowired
	private EntityManagerFactory entityManagerFactory;

	@BeforeEach
	void setUpClock() {
		at("2026-12-09T12:07:13");
	}

	@Test
	void 카드는_설명_팀원_수_이번_주_요약과_프로필_주인의_팀장_여부를_보인다() {
		long owner = member();
		long other = member();
		long viewer = member();
		TeamRef led = createTeam(owner, true);
		at("2026-12-09T12:07:20");
		TeamRef joined = createTeam(other, true);
		join(owner, joined);
		teamService.update(owner, led.id(), new UpdateTeamInput(null, "함께 푸는 팀", null));
		settleFirstWeek(owner, other);
		seedGrass(owner, MON.plusDays(2), Set.of(MON, MON.plusDays(1), MON.plusDays(2)));
		postAt("2026-12-09T12:20:01", owner, PostType.DEVLOG, "통과", true, null);

		JsonNode teams = cards(viewer, owner);

		assertThat(teams).hasSize(2);
		JsonNode first = teams.get(0);
		assertThat(first.path("id").asLong()).isEqualTo(led.id());
		assertThat(first.path("description").asString()).isEqualTo("함께 푸는 팀");
		assertThat(first.path("memberCount").asInt()).isEqualTo(1);
		assertThat(first.path("isLeader").asBoolean()).isTrue();
		assertThat(first.path("weekSummary").path("weekStart").asString()).isEqualTo("2026-12-07");
		assertThat(counts(first.path("weekSummary"))).containsExactly(1, 0, 0, 0);
		JsonNode second = teams.get(1);
		assertThat(second.path("id").asLong()).isEqualTo(joined.id());
		assertThat(second.path("description").isNull()).isTrue();
		assertThat(second.path("memberCount").asInt()).isEqualTo(2);
		assertThat(second.path("isLeader").asBoolean()).isFalse();
		assertThat(counts(second.path("weekSummary"))).containsExactly(1, 0, 1, 0);
		// 내 팀 목록의 요약과 같은 값이고, 팀장 여부는 보는 사람이 아니라 프로필 주인 기준이다
		assertThat(second.path("weekSummary")).isEqualTo(summaryOf(myTeams(other), joined.id()));
		assertThat(cards(other, owner)).isEqualTo(teams);
	}

	@Test
	void 비공개_팀과_삭제된_팀은_본인과_관리자에게도_카드가_나오지_않는다() {
		long owner = member();
		TeamRef open = createTeam(owner, true);
		TeamRef secret = createTeam(owner, false);
		TeamRef deleted = createTeam(owner, true);
		teamService.update(owner, secret.id(), new UpdateTeamInput(null, "비밀 설명", null));
		leaveService.delete(owner, deleted.id());

		for (long viewer : new long[] {member(), owner, admin()}) {
			GraphQlResponse response = request(viewer, owner);
			JsonNode teams = response.data().path("profile").path("teams");
			assertThat(teams).hasSize(1);
			assertThat(teams.get(0).path("id").asLong()).isEqualTo(open.id());
			assertThat(response.rawBody()).doesNotContain("비밀 설명");
		}

		// 공개로 있다가 비공개로 바꾸면 바로 빠진다
		teamService.update(owner, open.id(), new UpdateTeamInput(null, null, false));
		assertThat(cards(member(), owner)).isEmpty();
	}

	@Test
	void 떠난_팀원은_팀원_수에서_빠진다() {
		long owner = member();
		long leaver = member();
		TeamRef team = createTeam(owner, true);
		join(leaver, team);
		assertThat(cards(owner, owner).get(0).path("memberCount").asInt()).isEqualTo(2);

		leaveService.leave(leaver, team.id());

		assertThat(cards(owner, owner).get(0).path("memberCount").asInt()).isEqualTo(1);
		assertThat(cards(owner, leaver)).isEmpty();
	}

	@Test
	void 팀이_늘어도_쿼리_수는_그대로다() {
		long viewer = member();
		long one = member();
		createTeam(one, true);
		long many = member();
		for (int i = 0; i < 5; i++) {
			createTeam(many, true);
		}

		long forOne = statements(() -> assertThat(cards(viewer, one)).hasSize(1));
		long forMany = statements(() -> assertThat(cards(viewer, many)).hasSize(5));

		assertThat(forMany).isEqualTo(forOne);
	}

	private JsonNode cards(long viewer, long target) {
		return request(viewer, target).data().path("profile").path("teams");
	}

	private GraphQlResponse request(long viewer, long target) {
		GraphQlResponse response = graphQl.post(bearerFor(viewer), CARDS, Map.of("id", Long.toString(target)));
		assertThat(response.hasErrors()).as(response.rawBody()).isFalse();
		return response;
	}

	private long statements(Runnable work) {
		Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
		boolean enabled = statistics.isStatisticsEnabled();
		statistics.setStatisticsEnabled(true);
		statistics.clear();
		try {
			work.run();
			return statistics.getPrepareStatementCount();
		}
		finally {
			statistics.setStatisticsEnabled(enabled);
		}
	}

}
