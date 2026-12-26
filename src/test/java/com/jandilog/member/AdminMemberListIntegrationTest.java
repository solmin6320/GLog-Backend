package com.jandilog.member;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.member.domain.MemberRole;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.testsupport.auth.AuthIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 관리자 회원 명단 adminMembers: 검색어·상태 필터·가입 최신순 커서 20개 (기능명세서 9장 '회원 관리', Q-06)
class AdminMemberListIntegrationTest extends AuthIntegrationTest {

	private static final String LIST = """
			query($q: String, $s: MemberStatus, $after: String) { adminMembers(query: $q, status: $s, after: $after) {
			  items { id githubLogin nickname profileImageUrl status role createdAt suspendedAt suspendReason } nextCursor } }""";
	private static final String SUSPEND = "mutation($id: ID!, $r: String!) { suspendMember(memberId: $id, reason: $r) { id } }";

	private long admin;

	@BeforeEach
	void setUpAdmin() {
		admin = members.admin();
	}

	private GraphQlResponse list(String query, String status, String after) {
		Map<String, Object> variables = new HashMap<>();
		variables.put("q", query);
		variables.put("s", status);
		variables.put("after", after);
		return graphQl.post(bearerFor(admin), LIST, variables);
	}

	private JsonNode page(String query, String status, String after) {
		GraphQlResponse response = list(query, status, after);
		assertThat(response.hasErrors()).as(response.rawBody()).isFalse();
		return response.data().path("adminMembers");
	}

	private static List<Long> ids(JsonNode page) {
		List<Long> ids = new ArrayList<>();
		page.path("items").forEach(item -> ids.add(item.path("id").asLong()));
		return ids;
	}

	// 관리자 계정(u+표식)과 겹치지 않는 검색 표식
	private String mark() {
		return "m" + members.tag();
	}

	// 표식이 든 로그인으로 가입 시각을 정해 넣는다
	private long memberAt(String suffix, LocalDateTime createdAt) {
		String login = mark() + "-" + suffix;
		return members.insert(MemberStatus.ACTIVE, MemberRole.MEMBER, login, login, createdAt, createdAt);
	}

	private void assertError(GraphQlResponse response, ErrorCode expected) {
		assertThat(response.errorCode()).as(response.rawBody()).isEqualTo(expected.name());
	}

	@Test
	void 검색어로_좁힌_명단은_가입_최신순이고_같은_시각이면_id가_큰_회원이_먼저다() {
		LocalDateTime same = LocalDateTime.of(2030, 5, 1, 9, 0);
		long oldest = memberAt("a", LocalDateTime.of(2030, 1, 1, 9, 0));
		long sameSmall = memberAt("b", same);
		long sameLarge = memberAt("c", same);
		long newest = memberAt("d", LocalDateTime.of(2030, 9, 1, 9, 0));

		JsonNode result = page(mark(), null, null);

		assertThat(ids(result)).containsExactly(newest, sameLarge, sameSmall, oldest);
		assertThat(result.path("nextCursor").isNull()).isTrue();
		JsonNode first = result.path("items").get(0);
		assertThat(first.path("status").asString()).isEqualTo("ACTIVE");
		assertThat(first.path("role").asString()).isEqualTo("MEMBER");
		assertThat(first.path("createdAt").asString()).isEqualTo("2030-09-01T09:00:00");
		assertThat(first.path("suspendedAt").isNull()).isTrue();
	}

	@Test
	void 프로필_사진_주소를_함께_주고_없으면_null이다() {
		long withPhoto = memberAt("photo", LocalDateTime.of(2030, 2, 1, 9, 0));
		long withoutPhoto = memberAt("none", LocalDateTime.of(2030, 1, 1, 9, 0));
		String url = "https://avatars.githubusercontent.com/u/1";
		jdbc.update("update member set profile_image_url = ? where id = ?", url, withPhoto);
		jdbc.update("update member set profile_image_url = null where id = ?", withoutPhoto);

		JsonNode items = page(mark(), null, null).path("items");

		assertThat(items.get(0).path("profileImageUrl").asString()).isEqualTo(url);
		assertThat(items.get(1).path("profileImageUrl").isNull()).isTrue();
	}

	@Test
	void 한_페이지는_20명이고_커서를_따라가면_빠짐없이_한_번씩_나온다() {
		List<Long> expected = new ArrayList<>();
		for (int i = 0; i < 45; i++) {
			expected.add(0, memberAt("p" + i, LocalDateTime.of(2030, 1, 1, 0, 0).plusMinutes(i % 30)));
		}

		List<Long> seen = new ArrayList<>();
		List<Integer> sizes = new ArrayList<>();
		String cursor = null;
		do {
			JsonNode result = page(mark(), null, cursor);
			sizes.add(result.path("items").size());
			seen.addAll(ids(result));
			cursor = result.path("nextCursor").isNull() ? null : result.path("nextCursor").asString();
		} while (cursor != null);

		assertThat(sizes).containsExactly(20, 20, 5);
		assertThat(seen).hasSize(45).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(expected);
	}

	@Test
	void 상태로_거르면_정지_회원만_또는_활성_회원만_나오고_정지_회원에는_사유가_보인다() {
		long active = memberAt("act", LocalDateTime.of(2030, 1, 1, 9, 0));
		long suspended = memberAt("sus", LocalDateTime.of(2030, 1, 2, 9, 0));
		GraphQlResponse done = graphQl.post(bearerFor(admin), SUSPEND, Map.of("id", Long.toString(suspended), "r", "신고 누적"));
		assertThat(done.hasErrors()).as(done.rawBody()).isFalse();

		JsonNode onlySuspended = page(mark(), "SUSPENDED", null);
		JsonNode onlyActive = page(mark(), "ACTIVE", null);
		JsonNode all = page(mark(), null, null);

		assertThat(ids(onlySuspended)).containsExactly(suspended);
		JsonNode row = onlySuspended.path("items").get(0);
		assertThat(row.path("status").asString()).isEqualTo("SUSPENDED");
		assertThat(row.path("suspendReason").asString()).isEqualTo("신고 누적");
		assertThat(row.path("suspendedAt").isString()).isTrue();
		assertThat(ids(onlyActive)).containsExactly(active);
		assertThat(ids(all)).containsExactly(suspended, active);
	}

	@Test
	void 닉네임이나_아이디_일부로_찾고_대소문자와_앞의_골뱅이는_무시한다() {
		String login = "Kim" + members.tag() + "Dev";
		long byLogin = members.insert(MemberStatus.ACTIVE, MemberRole.MEMBER, login, "닉네임");
		long byNickname = members.insert(MemberStatus.ACTIVE, MemberRole.MEMBER, "x" + members.tag() + "q",
				"홍길동" + members.tag());

		assertThat(ids(page("@kim" + members.tag().toUpperCase(), null, null))).containsExactly(byLogin);
		assertThat(ids(page("홍길동" + members.tag(), null, null))).containsExactly(byNickname);
		assertThat(ids(page(members.tag(), null, null))).contains(byLogin, byNickname);
	}

	@Test
	void 퍼센트와_밑줄은_글자_그대로_찾는다() {
		long plain = members.insert(MemberStatus.ACTIVE, MemberRole.MEMBER, "y" + members.tag() + "ab", "평범");

		assertThat(ids(page(members.tag() + "%", null, null))).isEmpty();
		assertThat(ids(page(members.tag() + "_b", null, null))).isEmpty();
		assertThat(ids(page(members.tag() + "ab", null, null))).containsExactly(plain);
	}

	@Test
	void 검색어가_비었으면_전체이고_한_글자나_50자_초과면_INVALID_INPUT이다() {
		long mine = memberAt("all", LocalDateTime.of(2099, 12, 31, 23, 59));

		assertThat(ids(page(null, null, null))).contains(mine);
		assertThat(ids(page("  ​ ", null, null))).contains(mine);
		assertThat(ids(page("@", null, null))).contains(mine);
		assertError(list("a", null, null), ErrorCode.INVALID_INPUT);
		assertError(list("a".repeat(51), null, null), ErrorCode.INVALID_INPUT);
		assertThat(list("a".repeat(50), null, null).hasErrors()).isFalse();
	}

	@Test
	void 읽을_수_없는_커서는_INVALID_INPUT이다() {
		assertError(list(null, null, "!!!"), ErrorCode.INVALID_INPUT);
		assertError(list(null, null, java.util.Base64.getUrlEncoder().withoutPadding()
				.encodeToString("2030-01-01T00:00:00|0".getBytes())), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 관리자만_볼_수_있다() {
		long plain = members.active();

		GraphQlResponse response = graphQl.post(bearerFor(plain), LIST, Map.of());

		assertError(response, ErrorCode.FORBIDDEN);
		assertThat(response.dataIsNull()).isTrue();
	}

}
