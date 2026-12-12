package com.jandilog.chat.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.chat.ChatNotifyIntegrationTest;

// 레포 연결 관리: 팀장 전용, 입력 검사, 중복, 같은 팀 채널, 비밀값 (기능명세서 12장, DB명세서 1-20)
class TeamRepoLinkIntegrationTest extends ChatNotifyIntegrationTest {

	private static final String FIELDS = "id repoFullName channel { id name } webhookUrl webhookSecret createdAt";
	private static final String LIST = "query($teamId: ID!) { teamRepoLinks(teamId: $teamId) { " + FIELDS + " } }";
	private static final String LINK = """
			mutation($teamId: ID!, $repo: String!, $channelId: ID!) {
			  linkTeamRepo(teamId: $teamId, repoFullName: $repo, channelId: $channelId) { %s }
			}""".formatted(FIELDS);
	private static final String CHANGE = """
			mutation($linkId: ID!, $channelId: ID!) { changeTeamRepoChannel(linkId: $linkId, channelId: $channelId) { %s } }
			""".formatted(FIELDS);
	private static final String UNLINK = "mutation($linkId: ID!) { unlinkTeamRepo(linkId: $linkId) }";
	private static final String REGENERATE = "mutation($linkId: ID!) { regenerateTeamRepoSecret(linkId: $linkId) { %s } }"
			.formatted(FIELDS);

	@Autowired
	private PlatformTransactionManager transactionManager;

	private GraphQlResponse link(long memberId, long teamId, String repo, long channelId) {
		return gql(memberId, LINK, Map.of("teamId", teamId, "repo", repo, "channelId", channelId));
	}

	@Test
	void 팀장이_레포를_연결하면_웹훅_주소와_64자_비밀값을_받고_목록에서_다시_본다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");

		GraphQlResponse created = link(leader, team.id(), " Jandi-Org/GLog ", channelId);

		assertGraphQlOk(created);
		JsonNode link = created.data().path("linkTeamRepo");
		String linkId = link.path("id").asText();
		assertThat(link.path("repoFullName").asText()).isEqualTo("Jandi-Org/GLog");
		assertThat(link.path("channel").path("id").asLong()).isEqualTo(channelId);
		assertThat(link.path("channel").path("name").asText()).isEqualTo("이슈");
		assertThat(link.path("webhookUrl").asText()).isEqualTo("http://localhost:8080/webhooks/github/" + linkId);
		assertThat(link.path("webhookSecret").asText()).matches("[0-9a-f]{64}");
		assertThat(link.path("createdAt").asText()).isNotBlank();
		assertThat(jdbc.queryForObject("select webhook_secret from team_repo_link where id = ?", String.class,
				Long.parseLong(linkId))).isEqualTo(link.path("webhookSecret").asText());

		GraphQlResponse list = gql(leader, LIST, Map.of("teamId", team.id()));
		assertGraphQlOk(list);
		assertThat(list.data().path("teamRepoLinks")).hasSize(1);
		assertThat(list.data().path("teamRepoLinks").path(0).path("webhookSecret").asText())
				.isEqualTo(link.path("webhookSecret").asText());
	}

	@Test
	void 연결할_때마다_비밀값이_새로_만들어진다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");

		String first = link(leader, team.id(), "a/one", channelId).data().path("linkTeamRepo").path("webhookSecret")
				.asText();
		String second = link(leader, team.id(), "a/two", channelId).data().path("linkTeamRepo").path("webhookSecret")
				.asText();

		assertThat(first).isNotEqualTo(second);
	}

	// ----- 비밀값 재발급 (S2-C04) -----

	@Test
	void 팀장이_비밀값을_재발급하면_옛_값은_바로_401이고_새_값으로_받는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		JsonNode created = link(leader, team.id(), "Owner/Repo", channelId).data().path("linkTeamRepo");
		long linkId = created.path("id").asLong();
		String oldSecret = created.path("webhookSecret").asText();
		String body = issuesBody("opened", "Owner/Repo", 3, "x");
		assertThat(webhook(linkId, "issues", oldSecret, newDeliveryId(), body).status()).isEqualTo(200);

		GraphQlResponse regenerated = gql(leader, REGENERATE, Map.of("linkId", linkId));

		assertGraphQlOk(regenerated);
		JsonNode link = regenerated.data().path("regenerateTeamRepoSecret");
		String newSecret = link.path("webhookSecret").asText();
		assertThat(newSecret).matches("[0-9a-f]{64}").isNotEqualTo(oldSecret);
		assertThat(link.path("id").asLong()).isEqualTo(linkId);
		assertThat(link.path("channel").path("id").asLong()).isEqualTo(channelId);
		assertThat(link.path("webhookUrl").asText()).endsWith("/webhooks/github/" + linkId);
		assertThat(webhook(linkId, "issues", oldSecret, newDeliveryId(), body).status()).isEqualTo(401);
		assertThat(webhook(linkId, "issues", newSecret, newDeliveryId(), body).status()).isEqualTo(200);
		assertThat(gql(leader, LIST, Map.of("teamId", team.id())).data().path("teamRepoLinks").path(0)
				.path("webhookSecret").asText()).isEqualTo(newSecret);
	}

	@Test
	void 재발급은_연결_행을_잠근_뒤_읽어_동시에_바뀐_값을_덮어쓰지_않는다() throws Exception {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long linkId = link(leader, team.id(), "Owner/Repo", channel(team.id(), "이슈")).data().path("linkTeamRepo")
				.path("id").asLong();
		long otherChannel = channel(team.id(), "다른");
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			// 다른 트랜잭션이 연결 행을 바꾸고 잠근 동안 재발급은 읽기 전에 기다린다 (C-17)
			Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
				jdbc.update("update team_repo_link set channel_id = ? where id = ?", otherChannel, linkId);
				locked.countDown();
				try {
					release.await(30, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
			assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
			Future<GraphQlResponse> regenerated = pool.submit(() -> gql(leader, REGENERATE, Map.of("linkId", linkId)));

			assertThatThrownBy(() -> regenerated.get(700, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			release.countDown();
			holder.get(10, TimeUnit.SECONDS);
			GraphQlResponse response = regenerated.get(10, TimeUnit.SECONDS);

			assertGraphQlOk(response);
			JsonNode regeneratedLink = response.data().path("regenerateTeamRepoSecret");
			assertThat(jdbc.queryForObject("select webhook_secret from team_repo_link where id = ?", String.class,
					linkId)).isEqualTo(regeneratedLink.path("webhookSecret").asText());
			// 잠그지 않고 먼저 읽으면 옛 채널로 응답하고 저장도 옛 채널로 되돌렸다
			assertThat(regeneratedLink.path("channel").path("id").asLong()).isEqualTo(otherChannel);
			assertThat(jdbc.queryForObject("select channel_id from team_repo_link where id = ?", Long.class, linkId))
					.isEqualTo(otherChannel);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void 팀장이_아닌_재발급은_연결_행_잠금을_기다리지_않고_바로_거부된다() throws Exception {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long linkId = link(leader, team.id(), "Owner/Repo", channel(team.id(), "이슈")).data().path("linkTeamRepo")
				.path("id").asLong();
		long outsider = member();
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			// 다른 트랜잭션이 연결 행을 잠근 동안 (S2-C20)
			Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
				jdbc.queryForObject("select id from team_repo_link where id = ? for update", Long.class, linkId);
				locked.countDown();
				try {
					release.await(30, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
			assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
			Future<GraphQlResponse> outsiderCall = pool.submit(() -> gql(outsider, REGENERATE, Map.of("linkId", linkId)));

			assertGraphQlError(outsiderCall.get(5, TimeUnit.SECONDS), ErrorCode.FORBIDDEN);
			release.countDown();
			holder.get(10, TimeUnit.SECONDS);
		} finally {
			release.countDown();
			pool.shutdownNow();
		}
	}

	@Test
	void 비밀값_재발급은_지금_팀장만_한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long admin = adminMember();
		long channelId = channel(team.id(), "이슈");
		long linkId = link(leader, team.id(), "Owner/Repo", channelId).data().path("linkTeamRepo").path("id").asLong();
		leaveService.transferLeadership(leader, team.id(), teammate);

		assertGraphQlError(gql(leader, REGENERATE, Map.of("linkId", linkId)), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(admin, REGENERATE, Map.of("linkId", linkId)), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(member(), REGENERATE, Map.of("linkId", linkId)), ErrorCode.FORBIDDEN);
		assertGraphQlError(gql(teammate, REGENERATE, Map.of("linkId", 987654321L)), ErrorCode.NOT_FOUND);
		assertGraphQlOk(gql(teammate, REGENERATE, Map.of("linkId", linkId)));
	}

	@Test
	void 같은_레포는_대소문자를_가리지_않고_중복이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		assertGraphQlOk(link(leader, team.id(), "Owner/Repo", channelId));

		assertGraphQlError(link(leader, team.id(), "owner/REPO", channelId), ErrorCode.CONFLICT);
	}

	@Test
	void 팀당_20번째까지_연결하고_21번째는_TEAM_REPO_LIMIT_EXCEEDED() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");
		for (int i = 1; i <= 19; i++) {
			link(team.id(), channelId, "owner/repo-" + i, "ab".repeat(32), leader);
		}
		assertGraphQlOk(link(leader, team.id(), "owner/repo-20", channelId));

		assertGraphQlError(link(leader, team.id(), "owner/repo-21", channelId), ErrorCode.TEAM_REPO_LIMIT_EXCEEDED);
		assertThat(jdbc.queryForObject("select count(*) from team_repo_link where team_id = ?", Long.class, team.id()))
				.isEqualTo(20L);

		// 하나를 해제하면 다시 연결할 수 있고, 다른 팀은 따로 센다
		long first = jdbc.queryForObject("select min(id) from team_repo_link where team_id = ?", Long.class, team.id());
		assertGraphQlOk(gql(leader, UNLINK, Map.of("linkId", first)));
		assertGraphQlOk(link(leader, team.id(), "owner/repo-21", channelId));
		long otherLeader = member();
		CreatedTeam other = chatTeam(otherLeader);
		assertGraphQlOk(link(otherLeader, other.id(), "owner/repo-1", channel(other.id(), "이슈")));
	}

	@Test
	void 다른_팀은_같은_레포를_연결할_수_있다() {
		long leaderA = member();
		long leaderB = member();
		CreatedTeam a = chatTeam(leaderA);
		CreatedTeam b = chatTeam(leaderB);

		assertGraphQlOk(link(leaderA, a.id(), "owner/repo", channel(a.id(), "이슈")));
		assertGraphQlOk(link(leaderB, b.id(), "owner/repo", channel(b.id(), "이슈")));
	}

	@Test
	void 레포_이름_형식이_틀리면_INVALID_INPUT() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long channelId = channel(team.id(), "이슈");

		assertGraphQlError(link(leader, team.id(), "owner", channelId), ErrorCode.INVALID_INPUT);
		assertGraphQlError(link(leader, team.id(), "https://github.com/owner/repo", channelId), ErrorCode.INVALID_INPUT);
		assertGraphQlError(link(leader, team.id(), "o/" + "r".repeat(140), channelId), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 다른_팀의_채널로는_연결할_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		CreatedTeam other = chatTeam(member());
		long otherChannel = channel(other.id(), "이슈");

		assertGraphQlError(link(leader, team.id(), "owner/repo", otherChannel), ErrorCode.NOT_FOUND);
	}

	@Test
	void 채널을_바꾸고_연결을_해제한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long first = channel(team.id(), "이슈");
		long second = channel(team.id(), "알림");
		long linkId = link(leader, team.id(), "owner/repo", first).data().path("linkTeamRepo").path("id").asLong();

		GraphQlResponse changed = gql(leader, CHANGE, Map.of("linkId", linkId, "channelId", second));
		assertGraphQlOk(changed);
		assertThat(changed.data().path("changeTeamRepoChannel").path("channel").path("id").asLong()).isEqualTo(second);
		assertThat(jdbc.queryForObject("select channel_id from team_repo_link where id = ?", Long.class, linkId))
				.isEqualTo(second);

		CreatedTeam other = chatTeam(member());
		assertGraphQlError(gql(leader, CHANGE, Map.of("linkId", linkId, "channelId", channel(other.id(), "남"))),
				ErrorCode.NOT_FOUND);

		assertGraphQlOk(gql(leader, UNLINK, Map.of("linkId", linkId)));
		assertThat(jdbc.queryForObject("select count(*) from team_repo_link where id = ?", Long.class, linkId))
				.isZero();
		assertGraphQlError(gql(leader, UNLINK, Map.of("linkId", linkId)), ErrorCode.NOT_FOUND);
	}

	// ----- 팀장 전용 -----

	@Test
	void 팀원_비팀원_팀원이_아닌_시스템_관리자는_쓸_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long outsider = member();
		long admin = adminMember();
		long channelId = channel(team.id(), "이슈");
		long linkId = link(leader, team.id(), "owner/repo", channelId).data().path("linkTeamRepo").path("id").asLong();

		for (long actor : new long[] { teammate, outsider, admin }) {
			assertGraphQlError(gql(actor, LIST, Map.of("teamId", team.id())), ErrorCode.FORBIDDEN);
			assertGraphQlError(link(actor, team.id(), "owner/other", channelId), ErrorCode.FORBIDDEN);
			assertGraphQlError(gql(actor, CHANGE, Map.of("linkId", linkId, "channelId", channelId)),
					ErrorCode.FORBIDDEN);
			assertGraphQlError(gql(actor, UNLINK, Map.of("linkId", linkId)), ErrorCode.FORBIDDEN);
		}
		assertThat(jdbc.queryForObject("select count(*) from team_repo_link where team_id = ?", Long.class, team.id()))
				.isEqualTo(1);
	}

	@Test
	void 팀장을_넘기면_예전_팀장은_쓸_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long next = joinedMember(team);
		leaveService.transferLeadership(leader, team.id(), next);

		assertGraphQlError(gql(leader, LIST, Map.of("teamId", team.id())), ErrorCode.FORBIDDEN);
		assertGraphQlOk(gql(next, LIST, Map.of("teamId", team.id())));
	}

	@Test
	void 삭제된_팀은_NOT_FOUND() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		jdbc.update("update team set deleted_at = now() where id = ?", team.id());

		assertGraphQlError(gql(leader, LIST, Map.of("teamId", team.id())), ErrorCode.NOT_FOUND);
	}

	@Test
	void 승인_대기_회원은_루트_필드에서_막힌다() {
		long pending = pendingMember();

		assertGraphQlError(gql(pending, LIST, Map.of("teamId", 1)), ErrorCode.ACCOUNT_PENDING);
	}

}
