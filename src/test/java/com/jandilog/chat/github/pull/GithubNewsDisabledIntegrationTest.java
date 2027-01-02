package com.jandilog.chat.github.pull;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import com.jandilog.chat.github.pull.service.ReviewOverdueService;

// 웹 화면이 배포되기 전: 이슈 소식만 올리고 리뷰 알림은 만들지 않지만 PR은 모은다 (2027-01-02)
@TestPropertySource(properties = "jandilog.github-news.enabled=false")
class GithubNewsDisabledIntegrationTest extends PullRequestIntegrationTest {

	@Autowired
	private ReviewOverdueService overdueService;

	@Test
	void 꺼_두면_이슈만_올리고_PR은_모으기만_한다() {
		Linked linked = linked();
		long bob = joinedMember(linked.team());

		assertThat(send(linked, "pull_request", pull(7).reviewers(githubIdOf(bob)).body("opened"))).isEqualTo(200);
		assertThat(send(linked, "issues", issuesBody("opened", REPO, 3, "이슈"))).isEqualTo(200);
		jdbc.update("update github_pull_request_reviewer set requested_at = requested_at - interval '25 hours'"
				+ " where github_id = ?", githubIdOf(bob));
		assertThat(overdueService.notifyOverdue()).isZero();

		assertThat(messagesIn(linked.channelId())).hasSize(1);
		assertThat(notificationsOf(bob)).allSatisfy(n -> assertThat(n.getPullRequestId()).isNull());
		assertThat(jdbc.queryForObject("""
				select count(*) from github_pull_request_reviewer r join github_pull_request p on p.id = r.pull_request_id
				where p.link_id = ? and p.waiting_since is not null and r.overdue_notified_at is null
				""", Long.class, linked.linkId())).isEqualTo(1);
	}

}
