package com.jandilog.post;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.post.domain.Post;
import com.jandilog.post.domain.PostType;
import com.jandilog.post.dto.CreatePostInput;
import com.jandilog.post.dto.PostSectionsInput;
import com.jandilog.post.dto.UpdatePostInput;
import com.jandilog.team.support.TeamIntegrationTest;

// 실전 공격 S2-01 재현: 팀 삭제와 같은 순간에 그 팀으로 글을 쓰거나 고쳐도 삭제된 팀에 연결된 글이 남지 않는다.
// 글 작성·수정은 새로 연결할 팀 행을 FOR SHARE로 잠근 뒤 확인하고, 팀 삭제는 FOR UPDATE로 잠근다
class PostTeamDeleteRaceIntegrationTest extends TeamIntegrationTest {

	private static final int ROUNDS = 8;
	private static final String OK = "OK";

	@Autowired
	private PlatformTransactionManager txManager;

	@Test
	void 공격_재현_팀_삭제와_동시에_그_팀으로_글을_써도_삭제된_팀에_연결된_글이_남지_않는다() throws Exception {
		for (int round = 0; round < ROUNDS; round++) {
			long leader = member();
			CreatedTeam team = newTeam(leader);
			long author = joinedMember(team);

			List<String> results = race(List.of(() -> leaveService.delete(leader, team.id()),
					() -> postService.create(author, createInput(team.id()))));

			assertThat(results.get(0)).isEqualTo(OK);
			// 글이 먼저면 삭제가 연결을 끊고, 삭제가 먼저면 글 작성이 거부된다
			assertThat(results.get(1)).isIn(OK, ErrorCode.POST_TEAM_INVALID.name());
			assertNoPostLinkedTo(team.id());
		}
	}

	@Test
	void 공격_재현_팀_삭제와_동시에_글을_그_팀으로_옮겨도_삭제된_팀에_연결된_글이_남지_않는다() throws Exception {
		for (int round = 0; round < ROUNDS; round++) {
			long leader = member();
			CreatedTeam team = newTeam(leader);
			long author = joinedMember(team);
			String postId = newPost(author, null);

			List<String> results = race(List.of(() -> leaveService.delete(leader, team.id()),
					() -> postService.update(author, postId, updateInput(team.id()))));

			assertThat(results.get(0)).isEqualTo(OK);
			assertThat(results.get(1)).isIn(OK, ErrorCode.POST_TEAM_INVALID.name());
			assertNoPostLinkedTo(team.id());
		}
	}

	@Test
	void 팀_삭제가_커밋되기_전에_시작한_글_작성은_삭제를_기다렸다가_거부되고_글이_남지_않는다() throws Exception {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long author = joinedMember(team);

		TransactionTemplate tx = new TransactionTemplate(txManager);
		tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		CountDownLatch deleted = new CountDownLatch(1);
		CountDownLatch createStarted = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			// 삭제 트랜잭션을 커밋 직전에 붙잡아 둔다
			Future<?> deleter = pool.submit(() -> tx.executeWithoutResult(status -> {
				leaveService.delete(leader, team.id());
				deleted.countDown();
				try {
					createStarted.await(10, TimeUnit.SECONDS);
					// 글 작성이 팀 행 잠금에서 기다릴 시간을 준다
					Thread.sleep(2000);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}));
			assertThat(deleted.await(20, TimeUnit.SECONDS)).isTrue();
			Future<Object> create = pool.submit(() -> {
				createStarted.countDown();
				try {
					return postService.create(author, createInput(team.id()));
				} catch (ApiException e) {
					return e;
				}
			});
			deleter.get(30, TimeUnit.SECONDS);
			Object result = create.get(30, TimeUnit.SECONDS);

			assertThat(result).isInstanceOfSatisfying(ApiException.class,
					e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.POST_TEAM_INVALID));
			assertNoPostLinkedTo(team.id());
			assertThat(mongo.count(Query.query(Criteria.where("authorId").is(author)), Post.class)).isZero();
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void 팀_연결_없는_글과_살아_있는_팀의_글은_지금처럼_쓴다() {
		long leader = member();
		CreatedTeam team = newTeam(leader);
		long author = joinedMember(team);

		String plain = newPost(author, null);
		String linked = newPost(author, team);
		postService.update(author, plain, updateInput(team.id()));

		assertThat(postIndexTeam(plain)).isEqualTo(team.id());
		assertThat(postIndexTeam(linked)).isEqualTo(team.id());
	}

	// post_index와 Mongo 어디에도 그 팀에 연결된 살아 있는 글이 없다
	private void assertNoPostLinkedTo(long teamId) {
		Integer indexed = jdbc.queryForObject("select count(*) from post_index where team_id = ?", Integer.class,
				teamId);
		assertThat(indexed).isZero();
		assertThat(mongo.count(Query.query(Criteria.where("teamId").is(teamId)), Post.class)).isZero();
	}

	private Long postIndexTeam(String postId) {
		return jdbc.queryForObject("select team_id from post_index where mongo_post_id = ?", Long.class, postId);
	}

	private static CreatePostInput createInput(long teamId) {
		return new CreatePostInput(PostType.DEVLOG, "경합 글", sections(), List.of(), List.of(), Long.toString(teamId));
	}

	private static UpdatePostInput updateInput(long teamId) {
		return new UpdatePostInput("경합 수정", sections(), List.of(), List.of(), Long.toString(teamId));
	}

	private static PostSectionsInput sections() {
		return new PostSectionsInput(null, null, null, "한 일", "배운 점");
	}

	@FunctionalInterface
	private interface Task {

		void run() throws Exception;

	}

	// 모든 작업을 같은 순간에 출발시켜 결과를 모은다. 정상 종료는 OK, 업무 오류는 오류 코드 이름
	private List<String> race(List<Task> tasks) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
		CountDownLatch ready = new CountDownLatch(tasks.size());
		CountDownLatch go = new CountDownLatch(1);
		try {
			List<Future<String>> futures = new ArrayList<>();
			for (Task task : tasks) {
				futures.add(pool.submit(() -> {
					ready.countDown();
					go.await(10, TimeUnit.SECONDS);
					try {
						task.run();
						return OK;
					} catch (ApiException e) {
						return e.getErrorCode().name();
					} catch (Throwable e) {
						return "UNEXPECTED:" + e.getClass().getName() + ":" + e.getMessage();
					}
				}));
			}
			assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
			go.countDown();
			List<String> results = new ArrayList<>();
			for (Future<String> future : futures) {
				results.add(future.get(60, TimeUnit.SECONDS));
			}
			return results;
		} finally {
			pool.shutdownNow();
		}
	}

}
