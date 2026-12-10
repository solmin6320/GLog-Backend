package com.jandilog.chat.github.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jandilog.chat.github.service.GithubEventParser.Accepted;
import com.jandilog.chat.github.service.GithubEventParser.Ignored;
import com.jandilog.chat.github.service.GithubEventParser.Ping;
import com.jandilog.chat.github.service.GithubEventParser.Result;

// 웹훅 이벤트 해석과 봇 문장 (기능명세서 12장 알리는 사건)
class GithubEventParserTest {

	private static final ObjectMapper JSON = new ObjectMapper();

	private static ObjectNode issues(String action, String title) {
		ObjectNode payload = JSON.createObjectNode();
		payload.put("action", action);
		payload.putObject("repository").put("full_name", "Owner/Repo");
		payload.putObject("sender").put("login", "alice");
		ObjectNode issue = payload.putObject("issue");
		issue.put("number", 12);
		issue.put("title", title);
		issue.put("html_url", "https://github.com/Owner/Repo/issues/12");
		return payload;
	}

	private static ObjectNode comment(String action) {
		ObjectNode payload = issues(action, "로그인 오류");
		payload.putObject("comment").putObject("user").put("login", "bob");
		return payload;
	}

	private static GithubIssueEvent accepted(Result result) {
		assertThat(result).isInstanceOf(Accepted.class);
		return ((Accepted) result).event();
	}

	@Test
	void ping은_핑으로_본다() {
		assertThat(GithubEventParser.parse("ping", JSON.createObjectNode())).isInstanceOf(Ping.class);
	}

	@Test
	void 다루지_않는_이벤트는_무시한다() {
		assertThat(GithubEventParser.parse("push", issues("opened", "x"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse("pull_request", issues("opened", "x"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse(null, issues("opened", "x"))).isInstanceOf(Ignored.class);
	}

	@Test
	void 이슈_열림() {
		GithubIssueEvent event = accepted(GithubEventParser.parse("issues", issues("opened", "로그인 오류")));

		assertThat(event.content()).isEqualTo("alice님이 이슈 #12 '로그인 오류'를 열었어요");
		assertThat(event.event()).isEqualTo("issues.opened");
		assertThat(event.repo()).isEqualTo("Owner/Repo");
		assertThat(event.issueNumber()).isEqualTo(12);
		assertThat(event.issueTitle()).isEqualTo("로그인 오류");
		assertThat(event.issueUrl()).isEqualTo("https://github.com/Owner/Repo/issues/12");
		assertThat(event.actorLogin()).isEqualTo("alice");
	}

	@Test
	void 이슈_닫힘과_다시_열림() {
		assertThat(accepted(GithubEventParser.parse("issues", issues("closed", "배포 실패"))).content())
				.isEqualTo("alice님이 이슈 #12 '배포 실패'를 닫았어요");
		assertThat(accepted(GithubEventParser.parse("issues", issues("reopened", "서버 점검"))).content())
				.isEqualTo("alice님이 이슈 #12 '서버 점검'을 다시 열었어요");
	}

	@Test
	void 담당자_지정() {
		ObjectNode payload = issues("assigned", "로그인 오류");
		payload.putObject("assignee").put("login", "bob");

		GithubIssueEvent event = accepted(GithubEventParser.parse("issues", payload));

		assertThat(event.content()).isEqualTo("alice님이 이슈 #12 '로그인 오류'의 담당자로 bob님을 지정했어요");
		assertThat(event.event()).isEqualTo("issues.assigned");
	}

	@Test
	void 이슈_댓글() {
		GithubIssueEvent event = accepted(GithubEventParser.parse("issue_comment", comment("created")));

		assertThat(event.content()).isEqualTo("bob님이 이슈 #12 '로그인 오류'에 댓글을 달았어요");
		assertThat(event.event()).isEqualTo("issue_comment.created");
		assertThat(event.actorLogin()).isEqualTo("bob");
	}

	@Test
	void 다루지_않는_동작은_무시한다() {
		assertThat(GithubEventParser.parse("issues", issues("edited", "x"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse("issues", issues("labeled", "x"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse("issues", issues("unassigned", "x"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse("issue_comment", comment("edited"))).isInstanceOf(Ignored.class);
		assertThat(GithubEventParser.parse("issue_comment", comment("deleted"))).isInstanceOf(Ignored.class);
	}

	@Test
	void PR_댓글은_무시한다() {
		ObjectNode payload = comment("created");
		((ObjectNode) payload.get("issue")).putObject("pull_request").put("url", "https://api.github.com/x");

		assertThat(GithubEventParser.parse("issue_comment", payload)).isInstanceOf(Ignored.class);
	}

	@Test
	void 제목은_앞_100자만_쓴다() {
		String title = "가".repeat(99) + "😀" + "나머지";

		GithubIssueEvent event = accepted(GithubEventParser.parse("issues", issues("opened", title)));

		assertThat(event.issueTitle()).isEqualTo("가".repeat(99) + "😀");
		assertThat(event.issueTitle().codePointCount(0, event.issueTitle().length())).isEqualTo(100);
		assertThat(event.content()).contains("'" + "가".repeat(99) + "😀'");
	}

	@Test
	void 제목의_줄바꿈은_빈_칸으로_바꾼다() {
		assertThat(GithubEventParser.title("첫 줄\r\n둘째\t줄")).isEqualTo("첫 줄 둘째 줄");
	}

	@Test
	void 조사는_끝_글자_받침을_따른다() {
		assertThat(GithubEventParser.objectParticle("오류")).isEqualTo("를");
		assertThat(GithubEventParser.objectParticle("점검")).isEqualTo("을");
		assertThat(GithubEventParser.objectParticle("버전 3")).isEqualTo("을");
		assertThat(GithubEventParser.objectParticle("버전 2")).isEqualTo("를");
		assertThat(GithubEventParser.objectParticle("bug")).isEqualTo("을(를)");
		assertThat(GithubEventParser.objectParticle("")).isEqualTo("을(를)");
	}

	@Test
	void https가_아닌_이슈_주소는_버린다() {
		ObjectNode payload = issues("opened", "x");
		((ObjectNode) payload.get("issue")).put("html_url", "javascript:alert(1)");

		assertThat(accepted(GithubEventParser.parse("issues", payload)).issueUrl()).isNull();
	}

	@Test
	void 필수_값이_빠지면_잘못된_본문이다() {
		ObjectNode noNumber = issues("opened", "x");
		((ObjectNode) noNumber.get("issue")).remove("number");
		ObjectNode noSender = issues("opened", "x");
		noSender.remove("sender");
		ObjectNode noRepo = issues("opened", "x");
		noRepo.remove("repository");
		ObjectNode noAssignee = issues("assigned", "x");

		assertThatThrownBy(() -> GithubEventParser.parse("issues", noNumber)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> GithubEventParser.parse("issues", noSender)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> GithubEventParser.parse("issues", noRepo)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> GithubEventParser.parse("issues", noAssignee)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 레포_이름을_꺼낸다() {
		JsonNode payload = issues("opened", "x");

		assertThat(GithubEventParser.repoFullName(payload)).isEqualTo("Owner/Repo");
		assertThat(GithubEventParser.repoFullName(JSON.createObjectNode())).isNull();
		assertThat(GithubEventParser.repoFullName(null)).isNull();
	}

}
