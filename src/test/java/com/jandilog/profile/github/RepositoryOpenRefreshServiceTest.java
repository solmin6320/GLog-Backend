package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.profile.github.RepositoryFetchException.Kind;
import com.jandilog.testsupport.auth.MutableClock;

// 레포를 열 때 갱신: 10분 기준, 푸시가 있을 때만 첫 화면, 공개가 아니면 지우기, 잔디 몫 · 월요일 동결
class RepositoryOpenRefreshServiceTest {

	private static final Instant NOW = Instant.parse("2027-01-02T03:00:00Z");
	private static final String KST_NOW = "2027-01-02T12:00:00";
	private static final String PUSHED = "2026-12-14T10:00:00";
	private static final String NEW_PUSH = "2027-01-02T11:00:00";
	private static final String FULL = "octocat/open";
	private static final GitHubRepository REPO = RepositoryViewHttpClientTest.repository("open", false, PUSHED);
	private static final RepositoryFirstView VIEW = RepositoryFirstView.empty("main");

	private final RepositoryInfoClient infoClient = mock(RepositoryInfoClient.class);
	private final RepositoryViewClient viewClient = mock(RepositoryViewClient.class);
	private final RepositoryInfoCacheService infos = mock(RepositoryInfoCacheService.class);
	private final RepositoryViewCacheService views = mock(RepositoryViewCacheService.class);
	private final GitHubProfileCacheService profiles = mock(GitHubProfileCacheService.class);
	private final GrassAutoRefreshService budget = mock(GrassAutoRefreshService.class);
	private final GrassMondayFreeze freeze = mock(GrassMondayFreeze.class);
	private final ExecutorService executor = mock(ExecutorService.class);
	private final Queue<Runnable> tasks = new ArrayDeque<>();
	private final MutableClock clock = new MutableClock();
	private final RepositoryOpenRefreshService service = new RepositoryOpenRefreshService(infoClient, viewClient,
			infos, views, profiles, budget, freeze, clock, executor);

	@BeforeEach
	void setUp() {
		clock.fixAt(NOW);
		when(budget.hasSpareCalls()).thenReturn(true);
		when(budget.reserveCalls(anyInt())).thenReturn(true);
		doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any());
		when(infoClient.fetchOne(any(), anyString())).thenReturn(info(KST_NOW, PUSHED));
		when(viewClient.fetch(any(), any())).thenReturn(VIEW);
		saved("2027-01-02T11:49:59", PUSHED);
	}

	private static RepositoryInfo info(String fetchedAt, String pushedAt) {
		return new RepositoryInfo(fetchedAt, null, List.of(), 0, 0, pushedAt, null, null, null);
	}

	private void saved(String fetchedAt, String pushedAt) {
		when(infos.find(1, FULL)).thenReturn(Optional.of(info(fetchedAt, pushedAt)));
		when(views.find(1, "open")).thenReturn(
				Optional.of(new RepositoryViewSnapshot(FULL, pushedAt, "2027-01-02T06:00:00", VIEW)));
	}

	private boolean offer() {
		return service.offer(1, 100L, REPO);
	}

	private void runAll() {
		while (!tasks.isEmpty()) {
			tasks.poll().run();
		}
	}

	@Test
	void 받은_지_10분이_지나야_맡기고_끝날_때까지_갱신_중이다() {
		saved("2027-01-02T11:50:00", PUSHED);
		assertThat(offer()).isFalse();

		saved("2027-01-02T11:49:59", PUSHED);
		assertThat(offer()).isTrue();
		assertThat(offer()).isTrue();
		assertThat(tasks).hasSize(1);

		runAll();
		assertThat(offer()).isFalse();
		verify(infoClient, times(1)).fetchOne(100L, FULL);
	}

	@Test
	void 푸시가_없으면_레포_정보만_받고_새_푸시가_있으면_첫_화면도_받는다() {
		offer();
		runAll();
		verify(infos).saveOne(1, FULL, info(KST_NOW, PUSHED));
		verifyNoInteractions(viewClient);

		clock.fixAt(NOW.plus(Duration.ofMinutes(10)));
		when(infoClient.fetchOne(any(), anyString())).thenReturn(info(KST_NOW, NEW_PUSH));
		offer();
		runAll();
		verify(viewClient).fetch(100L, REPO);
		verify(views).saveOne(1, "open", new RepositoryViewSnapshot(FULL, NEW_PUSH, "2027-01-02T12:10:00", VIEW));
	}

	@Test
	void 아직_받지_못한_레포는_바로_맡긴다() {
		saved(KST_NOW, PUSHED);
		when(views.find(1, "open")).thenReturn(Optional.empty());

		assertThat(offer()).isTrue();
		runAll();

		verify(views).saveOne(1, "open", new RepositoryViewSnapshot(FULL, PUSHED, KST_NOW, VIEW));
		// 너무 커서 저장하지 못해도 10분 안에는 다시 부르지 않는다
		assertThat(offer()).isFalse();
		clock.fixAt(NOW.plus(Duration.ofMinutes(10)));
		assertThat(offer()).isTrue();
	}

	@Test
	void 공개가_아니면_내용을_지우고_프로필_목록에서도_뺀다() {
		when(infoClient.fetchOne(any(), anyString())).thenThrow(new RepositoryFetchException(Kind.GONE, "비공개"));

		offer();
		runAll();

		verify(views).delete(1, "open");
		verify(infos).deleteOne(1, FULL);
		verify(profiles).removeRepository(1, FULL);
	}

	@Test
	void 첫_화면을_받다가_공개가_아닌_것을_알아도_지운다() {
		when(infoClient.fetchOne(any(), anyString())).thenReturn(info(KST_NOW, NEW_PUSH));
		when(viewClient.fetch(any(), any())).thenThrow(new RepositoryFetchException(Kind.GONE, "비공개"));

		offer();
		runAll();

		verify(infos).deleteOne(1, FULL);
		verify(profiles).removeRepository(1, FULL);
	}

	@Test
	void 그_밖의_실패는_옛_값을_두고_10분_쉰다() {
		when(infoClient.fetchOne(any(), anyString())).thenThrow(new RepositoryFetchException(Kind.FAILED, "502"));

		offer();
		runAll();

		verify(infos, never()).deleteOne(anyLong(), anyString());
		verify(views, never()).delete(anyLong(), anyString());
		verifyNoInteractions(profiles);
		assertThat(offer()).isFalse();
	}

	@Test
	void 잔디_몫이_모자라거나_월요일_동결이면_맡기지_않는다() {
		when(budget.hasSpareCalls()).thenReturn(false);
		assertThat(offer()).isFalse();
		when(budget.hasSpareCalls()).thenReturn(true);
		when(budget.reserveCalls(1)).thenReturn(false);
		assertThat(offer()).isFalse();
		when(budget.reserveCalls(1)).thenReturn(true);
		when(freeze.active()).thenReturn(true);
		assertThat(offer()).isFalse();
		assertThat(tasks).isEmpty();

		// 쉬는 까닭이 풀리면 다시 맡긴다
		when(freeze.active()).thenReturn(false);
		assertThat(offer()).isTrue();
	}

	@Test
	void 기다리다_월요일_동결에_들어가면_부르지_않고_잡은_몫을_돌려준다() {
		offer();
		when(freeze.active()).thenReturn(true);
		runAll();

		verifyNoInteractions(infoClient);
		verify(budget).releaseCalls(1);
	}

	@Test
	void 대기열이_차면_몫을_돌려주고_갱신_중이_아니다() {
		doAnswer(call -> {
			throw new RejectedExecutionException();
		}).when(executor).execute(any());

		assertThat(offer()).isFalse();
		verify(budget).releaseCalls(1);
	}

	@Test
	void 시간당_REST_상한을_넘으면_레포_정보만_받는다() {
		when(infoClient.fetchOne(any(), anyString())).thenReturn(info(KST_NOW, NEW_PUSH));
		int limit = RepositoryOpenRefreshService.REST_HOURLY_LIMIT / RepositoryViewClient.CALLS_PER_REPOSITORY;
		for (int i = 0; i <= limit; i++) {
			service.offer(1, 100L, RepositoryViewHttpClientTest.repository("r" + i, false, PUSHED));
		}
		runAll();

		verify(infoClient, times(limit + 1)).fetchOne(any(), anyString());
		verify(viewClient, times(limit)).fetch(any(), any());
	}

}
