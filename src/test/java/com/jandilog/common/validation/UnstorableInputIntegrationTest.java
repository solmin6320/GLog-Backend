package com.jandilog.common.validation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.jandilog.testsupport.admin.AdminIntegrationTest;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// DB가 받지 못하는 글자(NUL, 짝이 없는 서로게이트)는 어느 입력이든 INVALID_INPUT이고 오류 로그를 남기지 않는다 (S1-26-01)
@ExtendWith(OutputCaptureExtension.class)
class UnstorableInputIntegrationTest extends AdminIntegrationTest {

	private static final String NUL = "a\\u0000b";
	private static final String SURROGATE = "a\\ud800b";

	static Stream<Arguments> fields() {
		return Stream.of(
				"query($x: String!) { searchMembers(query: $x) { id } }",
				"query($x: String) { posts(type: DEVLOG, q: $x) { totalCount } }",
				"query($x: String) { adminMembers(query: $x) { items { id } } }",
				"query($x: String) { adminJudgments(keyword: $x) { weekStart } }",
				"query($x: String) { adminPosts(keyword: $x) { items { id } } }",
				"mutation($x: String!) { createTeam(input: { name: $x }) { inviteCode } }",
				"mutation($x: String!) { createNotice(input: { title: \\\"제목\\\", content: $x }) { id } }",
				"mutation($x: String!) { joinTeamByCode(code: $x) { id } }",
				"mutation($x: String!) { createPost(input: { type: DEVLOG, title: \\\"제목\\\", sections: { did: $x } }) { id } }",
				"mutation($x: String!) { createPost(input: { type: DEVLOG, title: \\\"제목\\\", sections: {}, tags: [$x] }) { id } }")
				.flatMap(query -> Stream.of(Arguments.of(query, NUL), Arguments.of(query, SURROGATE)));
	}

	private GraphQlResponse send(String authorization, String query, String value) {
		return graphQl.sendJson(authorization,
				"{\"query\":\"" + query + "\",\"variables\":{\"x\":\"" + value + "\"}}");
	}

	@ParameterizedTest
	@MethodSource("fields")
	void 저장할_수_없는_글자는_INVALID_INPUT이고_오류_로그가_없다(String query, String value, CapturedOutput output) {
		GraphQlResponse response = send("Bearer " + adminToken, query, value);

		assertThat(response.errorCode()).isEqualTo("INVALID_INPUT");
		assertThat(output).doesNotContain("예상하지 못한 오류");
	}

	@Test
	@DisplayName("변수가 아니라 쿼리에 바로 쓴 값도 막는다")
	void literalIsRejected() {
		assertThat(asAdmin("{ searchMembers(query: \"a\\u0000b\") { id } }").errorCode()).isEqualTo("INVALID_INPUT");
	}

	@Test
	@DisplayName("비로그인은 글자를 보기 전에 로그인 오류를 받는다")
	void loginIsCheckedFirst() {
		assertThat(send(null, "query($x: String!) { searchMembers(query: $x) { id } }", NUL).errorCode())
				.isEqualTo("UNAUTHENTICATED");
	}

	@Test
	@DisplayName("이모지와 줄바꿈이 든 글은 그대로 저장된다")
	void ordinaryTextIsStored() {
		GraphQlResponse response = send("Bearer " + adminToken,
				"mutation($x: String!) { createPost(input: { type: DEVLOG, title: \\\"제목\\\", sections: { did: $x } }) { sections { did } } }",
				"한글 \\ud83d\\ude00\\n끝");

		assertThat(dataOf(response).path("createPost").path("sections").path("did").asString()).isEqualTo("한글 😀\n끝");
	}

}
