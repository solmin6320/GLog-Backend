package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.team.support.TeamIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 헤더 회원 검색 (기능명세서 8장, 2026-12-14 사용자 결정). 다른 테스트 회원과 섞이지 않게 검색어에 이 실행의 표식을 넣는다
class MemberSearchIntegrationTest extends TeamIntegrationTest {

	private static final String SEARCH = "query($q: String!) { searchMembers(query: $q) { id nickname githubLogin profileImageUrl } }";
	private static final String SEARCH_FIRST = "query($q: String!, $first: Int) { searchMembers(query: $q, first: $first) { id } }";

	private long viewer;
	private String t;

	@BeforeEach
	void setUpViewer() {
		viewer = member();
		t = members.tag();
	}

	private long active(String login, String nickname) {
		return members.insert(MemberStatus.ACTIVE, MemberRole.MEMBER, login, nickname);
	}

	private List<Long> search(String query) {
		return ids(gql(viewer, SEARCH_FIRST, Map.of("q", query, "first", 10)), true);
	}

	private List<Long> ids(GraphQlResponse response, boolean ok) {
		if (ok) {
			assertGraphQlOk(response);
		}
		List<Long> ids = new ArrayList<>();
		for (JsonNode node : response.data().path("searchMembers")) {
			ids.add(node.path("id").asLong());
		}
		return ids;
	}

	@Test
	void 정확히_같음_앞부분_같음_그_밖_순서이고_같은_순위는_아이디_오름차순이다() {
		String q = "q" + t;
		// 순위 2: 닉네임·아이디 어딘가에 들어 있음
		long containsByNickname = active("b" + t, "가" + q);
		long containsByLogin = active("a-" + q, "c" + t);
		// 순위 1: 앞부분이 같음
		long prefixByNickname = active("s" + t, q.toUpperCase() + "닉");
		long prefixByLogin = active(q + "-p", "d" + t);
		// 순위 0: 정확히 같음 (대소문자 무시)
		long exactByNickname = active("r" + t, q.toUpperCase());
		long exactByLogin = active(q, "e" + t);

		assertThat(search(q)).containsExactly(exactByLogin, exactByNickname, prefixByLogin, prefixByNickname,
				containsByLogin, containsByNickname);
	}

	@Test
	void 응답은_id_닉네임_아이디_사진을_준다() {
		long target = active("n" + t + "-one", "닉네임" + t);

		GraphQlResponse response = gql(viewer, SEARCH, Map.of("q", "닉네임" + t));

		assertGraphQlOk(response);
		JsonNode row = response.data().path("searchMembers").get(0);
		assertThat(row.path("id").asLong()).isEqualTo(target);
		assertThat(row.path("nickname").asString()).isEqualTo("닉네임" + t);
		assertThat(row.path("githubLogin").asString()).isEqualTo("n" + t + "-one");
		assertThat(row.path("profileImageUrl").isNull()).isTrue();
	}

	@Test
	void 맨_앞_골뱅이_하나와_앞뒤_빈_칸을_뗀다() {
		long target = active("at" + t, "at" + t);

		assertThat(search("@at" + t)).containsExactly(target);
		assertThat(search("  @ at" + t + "​ ")).containsExactly(target);
		// 골뱅이는 하나만 뗀다
		assertThat(search("@@at" + t)).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"a", "@a", "  ", "@", "​가​"})
	void 다듬은_뒤_2자_미만이면_잘못된_입력이다(String query) {
		assertGraphQlError(gql(viewer, SEARCH, Map.of("q", query)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 오십자까지_받고_오십일자는_잘못된_입력이다() {
		assertGraphQlOk(gql(viewer, SEARCH, Map.of("q", "가".repeat(50))));
		assertGraphQlOk(gql(viewer, SEARCH, Map.of("q", "@" + "a".repeat(50))));
		assertGraphQlError(gql(viewer, SEARCH, Map.of("q", "가".repeat(51))), ErrorCode.INVALID_INPUT);
		assertGraphQlOk(gql(viewer, SEARCH, Map.of("q", "ab")));
	}

	@Test
	void 관리자와_부른_본인도_ACTIVE면_나온다() {
		long admin = members.insert(MemberStatus.ACTIVE, MemberRole.ADMIN, "w" + t + "-admin", "w" + t + "-admin");
		long me = active("w" + t + "-me", "w" + t + "-me");

		assertThat(ids(gql(me, SEARCH_FIRST, Map.of("q", "w" + t, "first", 10)), true)).containsExactly(admin, me);
	}

	@Test
	void 퍼센트_밑줄_역슬래시는_글자_그대로_찾는다() {
		long percent = active("pc" + t + "-1", t + "%x");
		active("pc" + t + "-2", t + "ax");
		long underscore = active("us" + t + "-1", t + "_y");
		active("us" + t + "-2", t + "by");
		long backslash = active("bs" + t + "-1", t + "\\z");
		active("bs" + t + "-2", t + "zz");
		long bang = active("bg" + t + "-1", t + "!w");
		active("bg" + t + "-2", t + "w");

		assertThat(search(t + "%")).containsExactly(percent);
		assertThat(search(t + "_")).containsExactly(underscore);
		assertThat(search(t + "\\")).containsExactly(backslash);
		assertThat(search(t + "!")).containsExactly(bang);
	}

	@Test
	void first는_1에서_10으로_자르고_기본은_5다() {
		String q = "m" + t;
		for (int i = 10; i < 22; i++) {
			active(q + "-" + i, q + "-" + i);
		}

		assertThat(ids(gql(viewer, SEARCH, Map.of("q", q)), true)).hasSize(5);
		assertThat(ids(gql(viewer, SEARCH_FIRST, Map.of("q", q, "first", 3)), true)).hasSize(3);
		assertThat(ids(gql(viewer, SEARCH_FIRST, Map.of("q", q, "first", 100)), true)).hasSize(10);
		assertThat(ids(gql(viewer, SEARCH_FIRST, Map.of("q", q, "first", 0)), true)).hasSize(1);
		assertThat(ids(gql(viewer, SEARCH_FIRST, Map.of("q", q, "first", -5)), true)).hasSize(1);
	}

	@Test
	void 로그인하지_않으면_부를_수_없다() {
		assertGraphQlError(graphQl.post(null, SEARCH, Map.of("q", "ab")), ErrorCode.UNAUTHENTICATED);
	}

	private static final String BY_GITHUB_IDS = "query($ids: [ID!]!) { membersByGithubIds(githubIds: $ids) { githubId memberId } }";

	private long githubId(long memberId) {
		return jdbc.queryForObject("SELECT github_id FROM member WHERE id = ?", Long.class, memberId);
	}

	@Test
	void GitHub_숫자_id로_활성_회원만_찾는다() {
		long found = active("g" + t, "g" + t);
		long suspended = members.insert(MemberStatus.SUSPENDED, MemberRole.MEMBER, "s" + t, "s" + t);
		String id = Long.toString(githubId(found));

		GraphQlResponse response = gql(viewer, BY_GITHUB_IDS,
				Map.of("ids", List.of(id, id, Long.toString(githubId(suspended)), "9223372036854775807")));

		assertGraphQlOk(response);
		JsonNode rows = response.data().path("membersByGithubIds");
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0).path("githubId").asString()).isEqualTo(id);
		assertThat(rows.get(0).path("memberId").asLong()).isEqualTo(found);
	}

	@Test
	void GitHub_id는_1개부터_6개까지의_양의_정수만_받는다() {
		assertGraphQlOk(gql(viewer, BY_GITHUB_IDS, Map.of("ids", List.of("1", "2", "3", "4", "5", "6"))));
		for (List<String> ids : List.of(List.<String>of(), List.of("1", "2", "3", "4", "5", "6", "7"), List.of("0"),
				List.of("-1"), List.of("octocat"))) {
			assertGraphQlError(gql(viewer, BY_GITHUB_IDS, Map.of("ids", ids)), ErrorCode.INVALID_INPUT);
		}
	}

}
