package com.jandilog.post;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import tools.jackson.databind.JsonNode;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;
import com.jandilog.testsupport.board.BoardIntegrationTest;

// 무거운 글 조회 방어를 운영 기본값으로 둔다: 검색 회원당 1분 60번, 건수·태그 줄 60초 저장 (2026-12-26 사용자 결정)
@TestPropertySource(properties = {
		"jandilog.write-limit.post-search=60",
		"jandilog.post-read-cache.ttl=60s" })
class PostReadDefenseIntegrationTest extends BoardIntegrationTest {

	private static final String SEARCH = "query($q: String) { posts(type: DEVLOG, q: $q) { items { id } } }";
	private static final String COUNT_ONLY = "query($q: String) { posts(type: DEVLOG, q: $q) { totalCount } }";
	private static final String TS = "TROUBLESHOOTING";
	// 다른 테스트 글이 없는 먼 미래
	private static final Instant FUTURE = Instant.parse("2031-05-01T03:00:00Z");

	private final List<Long> searchers = new ArrayList<>();
	private long member;
	private String mark;

	@BeforeEach
	void setUp() {
		member = searcher(activeMember());
		mark = "d" + members.tag();
	}

	@AfterEach
	void cleanLimitKeys() {
		searchers.forEach(id -> redis.delete(limitKey(id)));
		searchers.clear();
	}

	private long searcher(long memberId) {
		searchers.add(memberId);
		return memberId;
	}

	private static String limitKey(long memberId) {
		return "ratelimit:write:post-search:" + memberId;
	}

	private GraphQlResponse search(long memberId, String query, String q) {
		return gql(bearerFor(memberId), query, vars("q", q));
	}

	// 별칭 n개로 묶은 검색
	private GraphQlResponse searchBundle(long memberId, int n) {
		String query = "query($q: String) { " + IntStream.range(0, n)
				.mapToObj(i -> "a" + i + ": posts(type: DEVLOG, q: $q) { totalCount }").collect(Collectors.joining(" ")) + " }";
		return search(memberId, query, mark);
	}

	private void assertRateLimited(GraphQlResponse response) {
		assertError(response, ErrorCode.RATE_LIMITED.name());
		JsonNode retryAfter = response.body().path("errors").path(0).path("extensions").path("retryAfterSeconds");
		assertThat(retryAfter.isNumber()).as(response.rawBody()).isTrue();
		assertThat(retryAfter.asLong()).isBetween(1L, 60L);
	}

	// ----- 검색 제한 -----

	@Test
	void 검색은_건수만_물어도_세고_60번째는_되고_61번째는_막는다() {
		for (int i = 1; i <= 60; i++) {
			ok(search(member, i % 2 == 0 ? COUNT_ONLY : SEARCH, mark));
		}

		assertRateLimited(search(member, SEARCH, mark));
		assertRateLimited(search(member, COUNT_ONLY, mark));
		// 검색어가 없는 목록과 다른 회원의 검색은 그대로 된다
		ok(search(member, SEARCH, null));
		ok(search(searcher(activeMember()), SEARCH, mark));
	}

	@Test
	void 별칭으로_묶은_검색은_하나씩_센다() {
		for (int i = 0; i < 14; i++) {
			ok(searchBundle(member, 4));
		}
		ok(searchBundle(member, 3));
		assertThat(redis.opsForValue().get(limitKey(member))).isEqualTo("59");

		// 60번째는 되고 61번째 별칭에만 오류가 붙는다
		GraphQlResponse response = searchBundle(member, 2);

		assertRateLimited(response);
		assertThat(response.body().path("errors").size()).isEqualTo(1);
		assertThat(response.body().path("errors").path(0).path("path").path(0).asString()).isEqualTo("a1");
	}

	@Test
	void 검색어가_없거나_빈_칸뿐인_목록은_세지_않는다() {
		ok(search(member, SEARCH, null));
		ok(search(member, SEARCH, ""));
		ok(search(member, COUNT_ONLY, "  \u200B "));
		ok(gql(bearerFor(member), "{ popularTags { tag } }", vars()));

		assertThat(redis.hasKey(limitKey(member))).isFalse();
	}

	@Test
	void 관리자의_검색도_60번까지다() {
		long admin = searcher(adminMember());
		redis.opsForValue().set(limitKey(admin), "60", Duration.ofSeconds(60));

		assertRateLimited(search(admin, SEARCH, mark));
	}

	// ----- 60초 저장 -----

	@Test
	void 건수는_60초_동안_저장한_값이고_글_목록은_바로_바뀐다() {
		clock.fixAt(FUTURE);
		newPost(member, recordPost("첫 글", mark));
		assertThat(postsPage(member, TS, mark, null, null).totalCount()).isEqualTo(1);

		clock.fixAt(FUTURE.plusSeconds(59));
		newPost(member, recordPost("둘째 글", mark));
		PostPage within = postsPage(member, TS, mark, null, null);
		assertThat(within.items()).hasSize(2);
		assertThat(within.totalCount()).isEqualTo(1);
		// 조건이 다르면 따로 센다
		assertThat(postsPage(member, "DEVLOG", mark, null, null).totalCount()).isZero();

		clock.fixAt(FUTURE.plusSeconds(60));
		assertThat(postsPage(member, TS, mark, null, null).totalCount()).isEqualTo(2);
	}

	@Test
	void 인기_태그는_60초_동안_저장한_값이다() {
		// 앞 테스트가 저장한 값이 남지 않게 하루 뒤로 잡는다
		Instant start = FUTURE.plusSeconds(86_400);
		clock.fixAt(start);
		newPost(member, recordPost("첫 글", mark));
		assertThat(tagCount()).isEqualTo(1);

		clock.fixAt(start.plusSeconds(59));
		newPost(member, recordPost("둘째 글", mark));
		assertThat(tagCount()).isEqualTo(1);

		clock.fixAt(start.plusSeconds(60));
		assertThat(tagCount()).isEqualTo(2);
	}

	private int tagCount() {
		JsonNode tags = ok(gql(bearerFor(member), "{ popularTags(type: TROUBLESHOOTING) { tag count } }", vars())).data()
				.path("popularTags");
		for (JsonNode tag : tags) {
			if (tag.path("tag").asString().equals(mark)) {
				return tag.path("count").asInt();
			}
		}
		return 0;
	}

}
