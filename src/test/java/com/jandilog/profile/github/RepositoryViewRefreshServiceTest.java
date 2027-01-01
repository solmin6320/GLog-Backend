package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.profile.github.RepositoryFetchException.Kind;
import com.jandilog.testsupport.auth.MutableClock;

// 새벽 레포 첫 화면 갱신: 바뀐 레포만, 오늘 받은 프로필만, 호출 상한·한도 멈춤·월요일 동결
class RepositoryViewRefreshServiceTest {

	private static final String TODAY = "2026-12-15T06:00:00";
	private static final String PUSHED = "2026-12-14T10:00:00";
	private static final String OLD_PUSH = "2026-12-01T00:00:00";
	private static final RepositoryFirstView VIEW = RepositoryFirstView.empty("main");

	private final JudgmentSourceRepository sources = mock(JudgmentSourceRepository.class);
	private final GitHubProfileCacheService profiles = mock(GitHubProfileCacheService.class);
	private final RepositoryViewCacheService views = mock(RepositoryViewCacheService.class);
	private final RepositoryViewClient client = mock(RepositoryViewClient.class);
	private final RepositoryInfoRefreshService infos = mock(RepositoryInfoRefreshService.class);
	private final GrassMondayFreeze freeze = mock(GrassMondayFreeze.class);
	private final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
	private final MutableClock clock = new MutableClock();
	private final RepositoryViewRefreshService service = new RepositoryViewRefreshService(sources, profiles, views,
			client, infos, freeze, clock, executor);

	@BeforeEach
	void setUp() {
		clock.fixAt(LocalDateTime.of(2026, 12, 15, 6, 5).atZone(ZoneId.of("Asia/Seoul")).toInstant());
		when(freeze.remaining()).thenReturn(Optional.empty());
		when(client.fetch(any(), any())).thenReturn(VIEW);
		when(views.save(anyLong(), anyString(), any())).thenReturn(true);
	}

	private static GitHubRepository repo(String name) {
		return RepositoryViewHttpClientTest.repository(name, false, PUSHED);
	}

	private void members(long... ids) {
		when(sources.findActiveMembers()).thenReturn(java.util.Arrays.stream(ids)
				.mapToObj(id -> new MemberRef(id, "octocat", id * 100)).toList());
	}

	private void profile(long memberId, String fetchedAt, GitHubRepository... repositories) {
		GitHubProfileData data = new GitHubProfileData(List.of(repositories), repositories.length, List.of(),
				GitHubSectionStatus.OK, List.of(), GitHubSectionStatus.OK, List.of(), 0);
		when(profiles.lookup(memberId)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT,
				new GitHubProfileSnapshot(memberId, fetchedAt, data)));
	}

	private void saved(long memberId, String name, String pushedAt) {
		saved(memberId, name, pushedAt, "2026-12-14T06:00:00");
	}

	private void saved(long memberId, String name, String pushedAt, String fetchedAt) {
		when(views.find(memberId, name)).thenReturn(
				Optional.of(new RepositoryViewSnapshot("octocat/" + name, pushedAt, fetchedAt, VIEW)));
	}

	@Test
	void 푸시_시각이_바뀐_레포와_처음_보는_레포만_받는다() {
		members(1);
		profile(1, TODAY, repo("same"), repo("pushed"), repo("fresh"));
		saved(1, "same", PUSHED);
		saved(1, "pushed", "2026-12-01T00:00:00");

		RepositoryViewRefreshService.Summary summary = service.refreshAll();

		assertThat(summary).isEqualTo(new RepositoryViewRefreshService.Summary(2, 2, 0, 0));
		verify(views).keepOnly(1, Set.of("same", "pushed", "fresh"));
		verify(client).fetch(100L, repo("pushed"));
		verify(client).fetch(100L, repo("fresh"));
		verify(client, never()).fetch(100L, repo("same"));
		verify(views).save(1, "pushed",
				new RepositoryViewSnapshot("octocat/pushed", PUSHED, "2026-12-15T06:05:00", VIEW));
	}

	@Test
	void 오늘_프로필을_받지_못한_회원은_TTL을_늘리지도_부르지도_않는다() {
		members(1, 2);
		profile(1, "2026-12-14T06:00:00", repo("a"));
		when(profiles.lookup(2)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));

		service.refreshAll();

		verifyNoInteractions(views, client);
	}

	@Test
	void 없어진_레포는_캐시를_지우고_실패한_레포는_2일까지_이전_캐시를_둔_채_이어서_받는다() {
		members(1);
		profile(1, TODAY, repo("gone"), repo("error"), repo("ok"));
		// 지금(12-15 06:05)에서 정확히 2일 전
		saved(1, "error", OLD_PUSH, "2026-12-13T06:05:00");
		when(client.fetch(100L, repo("gone"))).thenThrow(new RepositoryFetchException(Kind.GONE, "없음"));
		when(client.fetch(100L, repo("error"))).thenThrow(new RepositoryFetchException(Kind.FAILED, "502"));

		RepositoryViewRefreshService.Summary summary = service.refreshAll();

		assertThat(summary).isEqualTo(new RepositoryViewRefreshService.Summary(3, 1, 1, 1));
		verify(views).delete(1, "gone");
		verify(views, never()).delete(1, "error");
		verify(views).save(eq(1L), eq("ok"), any());
	}

	@Test
	void 새_푸시를_받지_못한_채_2일을_넘은_첫_화면은_지우고_푸시가_없는_레포는_오래돼도_둔다() {
		members(1);
		profile(1, TODAY, repo("error"), repo("ok"), repo("same"));
		saved(1, "error", OLD_PUSH, "2026-12-13T06:04:59");
		saved(1, "ok", OLD_PUSH, "2026-12-01T06:00:00");
		saved(1, "same", PUSHED, "2026-11-01T06:00:00");
		when(client.fetch(100L, repo("error"))).thenThrow(new RepositoryFetchException(Kind.FAILED, "502"));

		RepositoryViewRefreshService.Summary summary = service.refreshAll();

		assertThat(summary).isEqualTo(new RepositoryViewRefreshService.Summary(2, 1, 1, 1));
		verify(views).delete(1, "error");
		verify(views, never()).delete(1, "ok");
		verify(views, never()).delete(1, "same");
	}

	@Test
	void 한도로_멈춰_순서가_오지_않은_레포도_2일을_넘었으면_지운다() {
		members(1);
		profile(1, TODAY, repo("first"), repo("old"), repo("recent"));
		saved(1, "first", OLD_PUSH);
		saved(1, "old", OLD_PUSH, "2026-12-10T06:00:00");
		saved(1, "recent", OLD_PUSH);
		when(client.fetch(any(), any())).thenThrow(new RepositoryFetchException(Kind.STOP, "429"));

		assertThat(service.refreshAll().removed()).isEqualTo(1);

		verify(client, times(1)).fetch(any(), any());
		verify(views).delete(1, "old");
		verify(views, times(1)).delete(anyLong(), anyString());
	}

	@Test
	void 응답이_너무_큰_레포는_2일이_안_됐어도_바로_지우고_이어서_받는다() {
		members(1);
		profile(1, TODAY, repo("big"), repo("ok"));
		saved(1, "big", OLD_PUSH);
		when(client.fetch(100L, repo("big"))).thenThrow(new RepositoryFetchException(Kind.TOO_LARGE, "큼"));

		assertThat(service.refreshAll()).isEqualTo(new RepositoryViewRefreshService.Summary(2, 1, 0, 1));

		verify(views).delete(1, "big");
		verify(views).save(eq(1L), eq("ok"), any());
	}

	@Test
	void 저장_상한을_넘은_레포는_받은_것으로_세지_않는다() {
		members(1);
		profile(1, TODAY, repo("big"));
		when(views.save(eq(1L), eq("big"), any())).thenReturn(false);

		assertThat(service.refreshAll()).isEqualTo(new RepositoryViewRefreshService.Summary(1, 0, 0, 1));
	}

	@Test
	void 한도_응답이면_멈춘다() {
		members(1);
		profile(1, TODAY, repo("a"), repo("b"));
		when(client.fetch(any(), any())).thenThrow(new RepositoryFetchException(Kind.STOP, "429"));

		service.refreshAll();

		verify(client, times(1)).fetch(any(), any());
	}

	@Test
	void 한_번에_500개까지만_받고_회원마다_최근_레포부터_고르게_받는다() {
		long[] ids = IntStream.rangeClosed(1, 20).mapToLong(i -> i).toArray();
		members(ids);
		GitHubRepository[] repositories = IntStream.range(0, 30).mapToObj(i -> repo("r" + i))
				.toArray(GitHubRepository[]::new);
		for (long id : ids) {
			profile(id, TODAY, repositories);
		}

		RepositoryViewRefreshService.Summary summary = service.refreshAll();

		assertThat(summary.changed()).isEqualTo(600);
		assertThat(summary.fetched()).isEqualTo(500);
		verify(client).fetch(2000L, repositories[24]);
		verify(client, never()).fetch(any(), eq(repositories[25]));
		InOrder order = inOrder(client);
		order.verify(client).fetch(2000L, repositories[0]);
		order.verify(client).fetch(100L, repositories[1]);
	}

	@Test
	void 한_회원의_Redis_오류는_나머지를_막지_않는다() {
		members(1, 2);
		profile(1, TODAY, repo("a"));
		profile(2, TODAY, repo("b"));
		when(views.keepOnly(eq(1L), any())).thenThrow(new RedisConnectionFailureException("down"));

		assertThat(service.refreshAll().fetched()).isEqualTo(1);
		verify(views, never()).save(eq(1L), anyString(), any());
	}

	@Test
	void 동결_구간에는_GitHub를_부르지_않는다() {
		members(1);
		profile(1, TODAY, repo("a"));
		when(freeze.active()).thenReturn(true);

		service.refreshAll();

		verifyNoInteractions(client);
	}

	@Test
	void 월요일이면_동결이_끝난_1분_뒤로_미루고_기다리는_동안_또_맡기지_않는다() {
		when(freeze.remaining()).thenReturn(Optional.of(Duration.ofMinutes(100)));

		assertThat(service.requestRefresh()).isTrue();
		assertThat(service.requestRefresh()).isFalse();

		ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
		verify(executor, times(1)).schedule(task.capture(), eq(Duration.ofMinutes(101).toMillis()),
				eq(TimeUnit.MILLISECONDS));
		verify(sources, never()).findActiveMembers();

		// 실패해도 다음 갱신을 맡길 수 있다
		when(sources.findActiveMembers()).thenThrow(new IllegalStateException("DB"));
		task.getValue().run();
		assertThat(service.requestRefresh()).isTrue();
		verify(executor, times(2)).schedule(any(Runnable.class), anyLong(), any());
	}

}
