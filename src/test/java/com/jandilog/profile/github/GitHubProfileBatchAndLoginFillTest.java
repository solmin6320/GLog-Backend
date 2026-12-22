package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.member.service.GrassHistoryFillRequestedEvent;

// 새벽 6시 일괄 갱신(활성 회원 전원, 실패는 세고 넘어감)과 로그인 채우기(ABSENT·활성·예산·쉼)
class GitHubProfileBatchAndLoginFillTest {

	private final JudgmentSourceRepository sources = mock(JudgmentSourceRepository.class);
	private final GitHubProfileCacheService cache = mock(GitHubProfileCacheService.class);
	private final MemberRepository members = mock(MemberRepository.class);
	private final GrassAutoRefreshService budget = mock(GrassAutoRefreshService.class);
	private final RepositoryViewRefreshService repositoryViews = mock(RepositoryViewRefreshService.class);
	private final GitHubProfileScheduler scheduler = new GitHubProfileScheduler(sources, cache, repositoryViews);
	private final GrassMondayFreeze freeze = mock(GrassMondayFreeze.class);
	private final GitHubProfileLoginFillListener listener = new GitHubProfileLoginFillListener(cache, members, budget,
			freeze, new DirectExecutor());

	private static final GitHubProfileSnapshot SNAPSHOT = new GitHubProfileSnapshot(1L, "2026-12-14T06:00:00",
			GitHubProfileCacheServiceTest.data());

	// 맡긴 일을 그 자리에서 돌린다
	private static final class DirectExecutor extends AbstractExecutorService {

		@Override
		public void execute(Runnable command) {
			command.run();
		}

		@Override
		public void shutdown() {
		}

		@Override
		public List<Runnable> shutdownNow() {
			return List.of();
		}

		@Override
		public boolean isShutdown() {
			return false;
		}

		@Override
		public boolean isTerminated() {
			return false;
		}

		@Override
		public boolean awaitTermination(long timeout, TimeUnit unit) {
			return true;
		}

	}

	private Member member(long id) {
		Member member = Member.createActive(1000L + id, "user" + id, "회원" + id, LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", id);
		when(members.findById(id)).thenReturn(Optional.of(member));
		return member;
	}

	private void cacheState(long id, GrassCacheState state) {
		when(cache.lookup(id)).thenReturn(new GitHubProfileCacheService.Lookup(state,
				state == GrassCacheState.PRESENT ? SNAPSHOT : null));
	}

	@Test
	void 일괄_갱신은_활성_회원_모두를_숫자_id와_함께_부르고_실패는_세고_넘어간다() {
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "one", 101L),
				new MemberRef(2, "two", 102L), new MemberRef(3, "three", 103L)));
		when(cache.refresh(1, 101L, "one")).thenReturn(SNAPSHOT);
		when(cache.refresh(2, 102L, "two"))
				.thenThrow(new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "다른 계정"));
		when(cache.refresh(3, 103L, "three")).thenReturn(SNAPSHOT);

		GitHubProfileScheduler.Summary summary = scheduler.refreshAll();

		assertThat(summary).isEqualTo(new GitHubProfileScheduler.Summary(3, 2, 1, Map.of("IDENTITY_MISMATCH", 1)));
		verify(cache).refresh(3, 103L, "three");
		// 일괄 갱신은 화면용 시간당 예산을 쓰지 않는다
		verify(budget, never()).reserveCalls(anyInt());
	}

	@Test
	void 일괄_갱신_작업은_예외를_밖으로_내지_않는다() {
		when(sources.findActiveMembers()).thenThrow(new IllegalStateException("db down"));

		assertThatCode(scheduler::scheduledRefresh).doesNotThrowAnyException();
		// 프로필 갱신이 실패해도 레포 첫 화면 갱신은 맡긴다(오늘 받은 프로필만 쓴다)
		verify(repositoryViews).requestRefresh();
	}

	@Test
	void 로그인하면_캐시가_없는_활성_회원만_DB의_숫자_id로_채운다() {
		member(1);
		cacheState(1, GrassCacheState.ABSENT);
		when(budget.reserveCalls(2)).thenReturn(true);

		listener.onLogin(new GrassHistoryFillRequestedEvent(1, 999L, "stale-login"));

		verify(cache).refresh(1, 1001L, "user1");
	}

	@Test
	void 캐시가_있거나_Redis를_못_읽으면_채우지_않는다() {
		member(1);
		member(2);
		cacheState(1, GrassCacheState.PRESENT);
		cacheState(2, GrassCacheState.UNREADABLE);
		when(budget.reserveCalls(2)).thenReturn(true);

		listener.onLogin(new GrassHistoryFillRequestedEvent(1, 1001L, "user1"));
		listener.onLogin(new GrassHistoryFillRequestedEvent(2, 1002L, "user2"));

		verify(cache, never()).refresh(anyLong(), any(), anyString());
		verify(budget, never()).reserveCalls(anyInt());
	}

	@Test
	void 활성_회원이_아니거나_쉬는_중이거나_예산이_없으면_채우지_않는다() {
		when(members.findById(1L)).thenReturn(Optional.empty());
		member(2);
		cacheState(2, GrassCacheState.ABSENT);
		when(cache.inCooldown(2, "user2")).thenReturn(true);
		member(3);
		cacheState(3, GrassCacheState.ABSENT);
		when(budget.reserveCalls(2)).thenReturn(false);

		listener.onLogin(new GrassHistoryFillRequestedEvent(1, 1001L, "user1"));
		listener.onLogin(new GrassHistoryFillRequestedEvent(2, 1002L, "user2"));
		listener.onLogin(new GrassHistoryFillRequestedEvent(3, 1003L, "user3"));

		verify(cache, never()).refresh(anyLong(), any(), anyString());
	}

	@Test
	void 월요일_동결_구간에는_로그인해도_채우지_않는다() {
		member(1);
		cacheState(1, GrassCacheState.ABSENT);
		when(budget.reserveCalls(2)).thenReturn(true);
		when(freeze.active()).thenReturn(true);

		listener.onLogin(new GrassHistoryFillRequestedEvent(1, 1001L, "user1"));

		verify(cache, never()).refresh(anyLong(), any(), anyString());
		verify(budget, never()).reserveCalls(anyInt());
	}

	@Test
	void 로그인_채우기가_실패해도_예외를_밖으로_내지_않고_다음_로그인은_다시_맡는다() {
		member(1);
		cacheState(1, GrassCacheState.ABSENT);
		when(budget.reserveCalls(2)).thenReturn(true);
		when(cache.refresh(1, 1001L, "user1")).thenThrow(new GrassFetchException(HoldReason.API_ERROR, "실패"));

		assertThatCode(() -> listener.onLogin(new GrassHistoryFillRequestedEvent(1, 1001L, "user1")))
				.doesNotThrowAnyException();
		assertThat(listener.submit(1)).isTrue();
	}

}
