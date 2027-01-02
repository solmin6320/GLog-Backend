package com.jandilog.chat.github.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.jandilog.chat.domain.RepoNewsKind;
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

	private static GithubNewsEvent accepted(Result result) {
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
		assertThat(GithubEventParser.parse(null, issues("opened", "x"))).isInstanceOf(Ignored.class);
	}

	@Test
	void 이슈_열림() {
		GithubNewsEvent event = accepted(GithubEventParser.parse("issues", issues("opened", "로그인 오류")));

		assertThat(event.content()).isEqualTo("alice님이 이슈 #12 '로그인 오류'를 열었어요");
		assertThat(event.event()).isEqualTo("issues.opened");
		assertThat(event.repo()).isEqualTo("Owner/Repo");
		assertThat(event.number()).isEqualTo(12);
		assertThat(event.title()).isEqualTo("로그인 오류");
		assertThat(event.url()).isEqualTo("https://github.com/Owner/Repo/issues/12");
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

		GithubNewsEvent event = accepted(GithubEventParser.parse("issues", payload));

		assertThat(event.content()).isEqualTo("alice님이 이슈 #12 '로그인 오류'의 담당자로 bob님을 지정했어요");
		assertThat(event.event()).isEqualTo("issues.assigned");
	}

	@Test
	void 이슈_댓글() {
		GithubNewsEvent event = accepted(GithubEventParser.parse("issue_comment", comment("created")));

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

		GithubNewsEvent event = accepted(GithubEventParser.parse("issues", issues("opened", title)));

		assertThat(event.title()).isEqualTo("가".repeat(99) + "😀");
		assertThat(event.title().codePointCount(0, event.title().length())).isEqualTo(100);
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

	// ----- S2-C02 길이 상한 -----

	@Test
	void 아이디는_39자까지_자르고_봇_문장은_4000자를_넘지_않는다() {
		ObjectNode payload = issues("assigned", "x");
		((ObjectNode) payload.get("sender")).put("login", "a".repeat(1_000_000));
		payload.putObject("assignee").put("login", "b".repeat(500_000));

		GithubNewsEvent event = accepted(GithubEventParser.parse("issues", payload));

		assertThat(event.actorLogin()).isEqualTo("a".repeat(39));
		assertThat(event.content()).contains("b".repeat(39) + "님을").doesNotContain("b".repeat(40));
		assertThat(event.content().codePointCount(0, event.content().length())).isLessThanOrEqualTo(4000);
	}

	@Test
	void 댓글_작성자_아이디도_39자까지다() {
		ObjectNode payload = comment("created");
		((ObjectNode) payload.get("comment").get("user")).put("login", "c".repeat(100));

		assertThat(accepted(GithubEventParser.parse("issue_comment", payload)).actorLogin()).isEqualTo("c".repeat(39));
	}

	@Test
	void 앱_봇_아이디는_그대로_둔다() {
		ObjectNode payload = issues("closed", "x");
		((ObjectNode) payload.get("sender")).put("login", "github-actions[bot]");

		assertThat(accepted(GithubEventParser.parse("issues", payload)).actorLogin()).isEqualTo("github-actions[bot]");
	}

	@Test
	void 아이디와_제목의_제어_서식_문자는_지우고_줄바꿈은_빈_칸으로_바꾼다() {
		ObjectNode payload = issues("assigned", "보안\u202E공지\u2028다시\u0085로그인\u200B해 주세요");
		((ObjectNode) payload.get("sender")).put("login", "eve\n@all");
		payload.putObject("assignee").put("login", "\u202Emallory\u0000");

		GithubNewsEvent event = accepted(GithubEventParser.parse("issues", payload));

		assertThat(event.title()).isEqualTo("보안공지 다시로그인해 주세요");
		assertThat(event.actorLogin()).isEqualTo("eve @all");
		assertThat(event.content()).contains("mallory님을").doesNotContain("\u202E").doesNotContain("\u0000");
	}

	@Test
	void 제목의_짝이_없는_서로게이트는_지우고_이모지는_남긴다() {
		ObjectNode payload = issues("opened", "로그인" + (char) 0xD800 + " 오류 😀");

		assertThat(accepted(GithubEventParser.parse("issues", payload)).title()).isEqualTo("로그인 오류 😀");
	}

	@Test
	void 빈_칸과_서식_문자만_있는_아이디는_잘못된_본문이다() {
		ObjectNode payload = issues("opened", "x");
		((ObjectNode) payload.get("sender")).put("login", " \u200B\u202E ");

		assertThatThrownBy(() -> GithubEventParser.parse("issues", payload)).isInstanceOf(IllegalArgumentException.class);
	}

	// ----- S2-C03 이슈 주소 -----

	@Test
	void 연결한_레포의_그_이슈_주소만_남긴다() {
		assertThat(issueUrlOf("https://github.com/Owner/Repo/issues/12")).isEqualTo("https://github.com/Owner/Repo/issues/12");
		assertThat(issueUrlOf("https://github.com/owner/repo/issues/12")).isEqualTo("https://github.com/owner/repo/issues/12");
		assertThat(issueUrlOf("HTTPS://GITHUB.COM/OWNER/REPO/ISSUES/12")).isEqualTo("HTTPS://GITHUB.COM/OWNER/REPO/ISSUES/12");

		assertThat(issueUrlOf("https://evil.example/login")).isNull();
		assertThat(issueUrlOf("https://github.com/Other/Repo/issues/12")).isNull();
		assertThat(issueUrlOf("https://github.com/Owner/Repo/issues/13")).isNull();
		assertThat(issueUrlOf("https://github.com/Owner/Repo/issues/12/../../../../evil")).isNull();
		assertThat(issueUrlOf("https://github.com.evil.example/Owner/Repo/issues/12")).isNull();
		assertThat(issueUrlOf("https://github.com/Owner/Repo/issues/12?x=1")).isNull();
		assertThat(issueUrlOf("http://github.com/Owner/Repo/issues/12")).isNull();
	}

	@Test
	void 비ASCII_글자가_섞인_이슈_주소는_버린다() {
		// 터키어 ı·İ, 긴 s(ſ)는 equalsIgnoreCase로 i·s와 같게 보였다 (S2-C13)
		assertThat(issueUrlOf("https://g\u0131thub.com/Owner/Repo/issues/12")).isNull();
		assertThat(issueUrlOf("https://g\u0130thub.com/Owner/Repo/issues/12")).isNull();
		assertThat(issueUrlOf("https://github.com/Owner/Repo/\u0131ssues/12")).isNull();
		assertThat(issueUrlOf("http\u017F://github.com/Owner/Repo/issues/12")).isNull();
		assertThat(issueUrlOf("https://github.com/Owner/Repo/issues/\uFF11\uFF12")).isNull();
		assertThat(GithubEventParser.issueUrl("https://github.com/Owner/Repo/issues/12", "Owner/Repo", 12))
				.isEqualTo("https://github.com/Owner/Repo/issues/12");
	}

	private static String issueUrlOf(String url) {
		ObjectNode payload = issues("opened", "x");
		((ObjectNode) payload.get("issue")).put("html_url", url);
		return accepted(GithubEventParser.parse("issues", payload)).url();
	}

	@Test
	void https가_아닌_이슈_주소는_버린다() {
		ObjectNode payload = issues("opened", "x");
		((ObjectNode) payload.get("issue")).put("html_url", "javascript:alert(1)");

		assertThat(accepted(GithubEventParser.parse("issues", payload)).url()).isNull();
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

	// ----- PR · 릴리스 · 배포 (2027-01-02) -----

	private static ObjectNode pull(String action, String title) {
		ObjectNode payload = JSON.createObjectNode();
		payload.put("action", action);
		payload.putObject("repository").put("full_name", "Owner/Repo");
		payload.putObject("sender").put("login", "alice");
		payload.putObject("pull_request").put("number", 7).put("title", title).put("draft", false)
				.put("merged", false).put("html_url", "https://github.com/Owner/Repo/pull/7");
		return payload;
	}

	@Test
	void PR_올림과_초안_풀기는_올렸다고_알린다() {
		GithubNewsEvent opened = accepted(GithubEventParser.parse("pull_request", pull("opened", "로그인 고침")));

		assertThat(opened.kind()).isEqualTo(RepoNewsKind.PULL_REQUEST);
		assertThat(opened.event()).isEqualTo("pull_request.opened");
		assertThat(opened.number()).isEqualTo(7);
		assertThat(opened.title()).isEqualTo("로그인 고침");
		assertThat(opened.url()).isEqualTo("https://github.com/Owner/Repo/pull/7");
		assertThat(opened.content()).isEqualTo("alice님이 PR #7 '로그인 고침'을 올렸어요");
		assertThat(accepted(GithubEventParser.parse("pull_request", pull("ready_for_review", "배포"))).content())
				.isEqualTo("alice님이 PR #7 '배포'를 올렸어요");
	}

	@Test
	void PR_병합과_닫음을_가른다() {
		ObjectNode merged = pull("closed", "배포");
		((ObjectNode) merged.get("pull_request")).put("merged", true);

		GithubNewsEvent event = accepted(GithubEventParser.parse("pull_request", merged));
		assertThat(event.event()).isEqualTo("pull_request.merged");
		assertThat(event.content()).isEqualTo("alice님이 PR #7 '배포'를 병합했어요");
		GithubNewsEvent closed = accepted(GithubEventParser.parse("pull_request", pull("closed", "배포")));
		assertThat(closed.event()).isEqualTo("pull_request.closed");
		assertThat(closed.content()).isEqualTo("alice님이 PR #7 '배포'를 병합하지 않고 닫았어요");
	}

	@Test
	void 초안과_그_밖의_PR_동작은_올리지_않는다() {
		ObjectNode draft = pull("opened", "초안");
		((ObjectNode) draft.get("pull_request")).put("draft", true);

		assertThat(GithubEventParser.parse("pull_request", draft)).isInstanceOf(Ignored.class);
		for (String action : new String[] { "synchronize", "labeled", "edited", "review_requested" }) {
			assertThat(GithubEventParser.parse("pull_request", pull(action, "x"))).as(action)
					.isInstanceOf(Ignored.class);
		}
	}

	@Test
	void 다른_레포의_PR_주소는_버린다() {
		ObjectNode payload = pull("opened", "x");
		((ObjectNode) payload.get("pull_request")).put("html_url", "https://evil.example/Owner/Repo/pull/7");

		assertThat(accepted(GithubEventParser.parse("pull_request", payload)).url()).isNull();
	}

	private static ObjectNode review(String state) {
		ObjectNode payload = pull("submitted", "로그인 고침");
		payload.putObject("review").put("state", state).putObject("user").put("login", "bob");
		return payload;
	}

	@Test
	void 승인과_고칠_점은_올리고_글만_남긴_리뷰는_올리지_않는다() {
		assertThat(accepted(GithubEventParser.parse("pull_request_review", review("approved"))).content())
				.isEqualTo("bob님이 PR #7 '로그인 고침'을 승인했어요");
		GithubNewsEvent changes = accepted(
				GithubEventParser.parse("pull_request_review", review("changes_requested")));
		assertThat(changes.event()).isEqualTo("pull_request_review.changes_requested");
		assertThat(changes.content()).isEqualTo("bob님이 PR #7 '로그인 고침'에 고칠 점을 남겼어요");
		assertThat(GithubEventParser.parse("pull_request_review", review("commented"))).isInstanceOf(Ignored.class);
	}

	private static ObjectNode release(String action, String name, String tag, String url) {
		ObjectNode payload = pull(action, "x");
		payload.putObject("release").put("name", name).put("tag_name", tag).put("html_url", url);
		return payload;
	}

	@Test
	void 릴리스는_이름을_쓰고_없으면_태그를_쓴다() {
		String url = "https://github.com/Owner/Repo/releases/tag/v1.2.0";
		GithubNewsEvent named = accepted(
				GithubEventParser.parse("release", release("published", "첫 배포", "v1.2.0", url)));
		assertThat(named.kind()).isEqualTo(RepoNewsKind.RELEASE);
		assertThat(named.number()).isNull();
		assertThat(named.url()).isEqualTo(url);
		assertThat(named.content()).isEqualTo("alice님이 릴리스 '첫 배포'를 냈어요");

		GithubNewsEvent tagged = accepted(GithubEventParser.parse("release", release("published", "", "v1.2.0", url)));
		assertThat(tagged.title()).isEqualTo("v1.2.0");
		assertThat(GithubEventParser.parse("release", release("created", "x", "v1", url))).isInstanceOf(Ignored.class);
	}

	@Test
	void 릴리스_주소가_그_레포가_아니면_릴리스_목록으로_바꾼다() {
		for (String url : new String[] { "https://evil.example/x", "https://github.com/Owner/Repo/releases/tag/../../x",
				"https://github.com/Owner/Repo/releases/tag/a b", "https://github.com/Owner/Other/releases/tag/v1" }) {
			assertThat(accepted(GithubEventParser.parse("release", release("published", "x", "v1", url))).url()).as(url)
					.isEqualTo("https://github.com/Owner/Repo/releases");
		}
	}

	private static ObjectNode deployment(String state, String environment, boolean production, boolean transientEnv) {
		ObjectNode payload = pull("created", "x");
		payload.putObject("deployment_status").put("state", state);
		payload.putObject("deployment").put("environment", environment).put("production_environment", production)
				.put("transient_environment", transientEnv);
		return payload;
	}

	@Test
	void 운영_배포의_성공과_실패만_올린다() {
		GithubNewsEvent done = accepted(
				GithubEventParser.parse("deployment_status", deployment("success", "production", false, false)));
		assertThat(done.kind()).isEqualTo(RepoNewsKind.DEPLOYMENT);
		assertThat(done.event()).isEqualTo("deployment_status.success");
		assertThat(done.title()).isNull();
		assertThat(done.url()).isEqualTo("https://github.com/Owner/Repo/deployments");
		assertThat(done.content()).isEqualTo("운영 배포가 끝났어요");
		for (String state : new String[] { "failure", "error" }) {
			GithubNewsEvent failed = accepted(
					GithubEventParser.parse("deployment_status", deployment(state, "Production", false, false)));
			assertThat(failed.event()).isEqualTo("deployment_status.failure");
			assertThat(failed.content()).isEqualTo("운영 배포가 실패했어요");
		}
		for (String state : new String[] { "pending", "in_progress", "queued", "inactive" }) {
			assertThat(GithubEventParser.parse("deployment_status", deployment(state, "production", true, false)))
					.as(state).isInstanceOf(Ignored.class);
		}
	}

	@Test
	void 운영_환경은_이름과_운영_표시로_가린다() {
		assertThat(GithubEventParser.parse("deployment_status", deployment("success", "Production – glog", false, false)))
				.isInstanceOf(Accepted.class);
		assertThat(GithubEventParser.parse("deployment_status", deployment("success", "live", true, false)))
				.isInstanceOf(Accepted.class);
		for (String environment : new String[] { "Preview", "staging", "pre-production", "production-test", "" }) {
			assertThat(GithubEventParser.parse("deployment_status", deployment("success", environment, false, false)))
					.as(environment).isInstanceOf(Ignored.class);
		}
		assertThat(GithubEventParser.parse("deployment_status", deployment("success", "production", true, true)))
				.isInstanceOf(Ignored.class);
	}

}
