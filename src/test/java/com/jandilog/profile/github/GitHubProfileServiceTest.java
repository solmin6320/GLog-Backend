package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassAutoRefreshService;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.judgment.service.GrassManuallyRefreshedEvent;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileView;
import com.jandilog.testsupport.auth.MutableClock;

// 프로필의 GitHub 정보: 캐시만 읽고, 캐시가 없으면 바로 NOT_LOADED로 답한 뒤 뒤에서 한 번 채운다.
// 동시 2개·실패 쉼·시간당 예산·월요일 동결을 지키고, 잔디 [새로고침] 성공 뒤에는 본인 것을 다시 불러온다
class GitHubProfileServiceTest {

	private static final long MEMBER = 7L;
	private static final String LOGIN = "user7";

	private final GitHubProfileCacheService cache = mock(GitHubProfileCacheService.class);
	private final MemberRepository members = mock(MemberRepository.class);
	private final GrassAutoRefreshService budget = mock(GrassAutoRefreshService.class);
	private final GrassMondayFreeze freeze = mock(GrassMondayFreeze.class);
	private final MutableClock clock = new MutableClock();
	private final ExecutorService pool = GitHubProfileService.newExecutor();
	// 기본은 맡긴 일을 그 자리에서 돌려 결과를 바로 확인한다
	private final GitHubProfileService service = new GitHubProfileService(cache, members, budget, freeze, clock,
			new DirectExecutor());

	private static final GitHubProfileSnapshot SNAPSHOT = new GitHubProfileSnapshot(MEMBER, "2026-12-14T06:00:00",
			GitHubProfileCacheServiceTest.data());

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

	@AfterEach
	void stop() {
		pool.shutdownNow();
	}

	private static ProfileView profile(boolean mine) {
		return new ProfileView(MEMBER, "회원7", LOGIN, null, mine);
	}

	private static Member member(long id, String login) {
		Member member = Member.createActive(583224L + id, login, "회원" + id, LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", id);
		return member;
	}

	private void absent() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));
		when(members.findById(MEMBER)).thenReturn(Optional.of(member(MEMBER, LOGIN)));
		when(budget.reserveCalls(2)).thenReturn(true);
	}

	private void at(String kst) {
		clock.fixAt(LocalDateTime.parse(kst).atZone(ZoneId.of("Asia/Seoul")).toInstant());
	}

	private void present() {
		absent();
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT, SNAPSHOT));
		when(budget.hasSpareCalls()).thenReturn(true);
	}

	private void verifyNoFetch() {
		verify(cache, never()).refresh(anyLong(), any(), anyString());
	}

	@Test
	void 캐시가_있으면_그대로_주고_GitHub를_부르지_않는다() {
		at("2026-12-14T06:10:00");
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT, SNAPSHOT));

		ProfileGitHub github = service.view(profile(false));

		assertThat(github.status()).isEqualTo(ProfileGitHubStatus.OK);
		assertThat(github.fetchedAt()).isEqualTo("2026-12-14T06:00:00");
		assertThat(github.repositories()).hasSize(1);
		assertThat(github.repositoryCount()).isEqualTo(1);
		assertThat(github.projectsStatus()).isEqualTo(GitHubSectionStatus.NO_PERMISSION);
		assertThat(github.projectCount()).isNull();
		verifyNoFetch();
		verify(budget, never()).reserveCalls(anyInt());
	}

	@Test
	void 캐시가_없으면_본인이든_남이든_NOT_LOADED로_답하고_뒤에서_채운다() {
		absent();

		ProfileGitHub others = service.view(profile(false));
		ProfileGitHub mine = service.view(profile(true));

		for (ProfileGitHub github : List.of(others, mine)) {
			assertThat(github.status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
			assertThat(github.repositories()).isEmpty();
			assertThat(github.pinnedRepositories()).isEmpty();
			assertThat(github.organizations()).isEmpty();
			assertThat(github.projects()).isEmpty();
			assertThat(github.repositoryCount()).isNull();
			assertThat(github.projectCount()).isNull();
			assertThat(github.fetchedAt()).isNull();
			assertThat(github.organizationsStatus()).isEqualTo(GitHubSectionStatus.NOT_LOADED);
			assertThat(github.projectsStatus()).isEqualTo(GitHubSectionStatus.NOT_LOADED);
		}
		// 숫자 id와 아이디는 DB 값으로 부른다
		verify(cache, times(2)).refresh(MEMBER, 583231L, LOGIN);
		verify(budget, times(2)).reserveCalls(2);
	}

	@Test
	void 받은_지_10분이_지나면_본인이든_남이든_지금_값을_주고_뒤에서_다시_받는다() {
		present();
		at("2026-12-14T06:10:01");

		for (boolean mine : List.of(true, false)) {
			ProfileGitHub github = service.view(profile(mine));
			assertThat(github.status()).isEqualTo(ProfileGitHubStatus.OK);
			assertThat(github.fetchedAt()).isEqualTo("2026-12-14T06:00:00");
			assertThat(github.refreshing()).isTrue();
		}
		verify(cache, times(2)).refresh(MEMBER, 583231L, LOGIN);
	}

	@Test
	void 잔디_몫이_적거나_실패_뒤_쉬는_중이거나_동결이면_옛_값을_주고_갱신_중이_아니다() {
		present();
		at("2026-12-15T06:00:00");

		when(budget.hasSpareCalls()).thenReturn(false);
		assertThat(service.view(profile(false)).refreshing()).isFalse();
		when(budget.hasSpareCalls()).thenReturn(true);
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(true);
		assertThat(service.view(profile(false)).refreshing()).isFalse();
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(false);
		when(freeze.active()).thenReturn(true);
		assertThat(service.view(profile(false)).refreshing()).isFalse();
		verifyNoFetch();
	}

	@Test
	void 채우기가_오래_걸려도_응답은_기다리지_않고_도는_동안_같은_회원은_다시_맡지_않는다() throws Exception {
		absent();
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(1);
		when(cache.refresh(MEMBER, 583231L, LOGIN)).thenAnswer(invocation -> {
			release.await(5, TimeUnit.SECONDS);
			finished.countDown();
			return SNAPSHOT;
		});
		GitHubProfileService async = new GitHubProfileService(cache, members, budget, freeze, clock, pool);

		long started = System.nanoTime();
		assertThat(async.view(profile(false)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
		assertThat(async.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
		assertThat(async.view(profile(false)).refreshing()).isTrue();
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));

		release.countDown();
		assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
		verify(cache, timeout(2000).times(1)).refresh(MEMBER, 583231L, LOGIN);
		verify(budget, times(1)).reserveCalls(2);
	}

	@Test
	void 동시에_2개만_부르고_대기열까지_차면_잡은_예산을_돌려준다() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch started = new CountDownLatch(2);
		when(budget.reserveCalls(2)).thenReturn(true);
		when(cache.lookup(anyLong())).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));
		when(members.findById(anyLong())).thenAnswer(call -> {
			started.countDown();
			release.await(5, TimeUnit.SECONDS);
			return Optional.empty();
		});
		GitHubProfileService async = new GitHubProfileService(cache, members, budget, freeze, clock, pool);

		assertThat(view(async, 1).refreshing()).isTrue();
		assertThat(view(async, 2).refreshing()).isTrue();
		assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
		for (int i = 0; i < GitHubProfileService.QUEUE_CAPACITY; i++) {
			assertThat(view(async, 3 + i).refreshing()).isTrue();
		}
		verify(members, times(2)).findById(anyLong());
		verify(budget, never()).releaseCalls(anyInt());

		assertThat(view(async, 1000).refreshing()).isFalse();
		verify(budget, times(1)).releaseCalls(2);
		release.countDown();
	}

	private static ProfileGitHub view(GitHubProfileService service, long id) {
		return service.view(new ProfileView(id, "회원" + id, "user" + id, null, false));
	}

	@Test
	void Redis를_읽지_못하면_부르지_않고_NOT_LOADED() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.UNREADABLE, null));

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verifyNoFetch();
	}

	@Test
	void 실패_뒤_쉬는_동안은_부르지_않는다() {
		absent();
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(true);

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verify(budget, never()).reserveCalls(2);
		verifyNoFetch();
	}

	@Test
	void 채우기가_실패해도_조회는_NOT_LOADED로_답한다() {
		absent();
		when(cache.refresh(MEMBER, 583231L, LOGIN))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, 502, "GitHub 응답 상태 502", null));

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
		// 실패한 뒤에도 같은 회원을 다시 맡을 수 있다(쉼은 캐시 서비스가 센다)
		assertThat(service.offerFill(MEMBER, LOGIN)).isTrue();
	}

	@Test
	void 시간당_예산이_모자라면_부르지_않는다() {
		absent();
		when(budget.reserveCalls(2)).thenReturn(false);

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verifyNoFetch();
	}

	@Test
	void 월요일_동결_구간에는_채우지_않는다() {
		absent();
		when(freeze.active()).thenReturn(true);

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verify(budget, never()).reserveCalls(anyInt());
		verifyNoFetch();
	}

	@Test
	void 아이디가_바뀐_회원은_이전_캐시와_함께_IDENTITY_MISMATCH() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT, SNAPSHOT));
		when(cache.identityMismatch(MEMBER, LOGIN)).thenReturn(true);

		ProfileGitHub withCache = service.view(profile(false));
		assertThat(withCache.status()).isEqualTo(ProfileGitHubStatus.IDENTITY_MISMATCH);
		assertThat(withCache.repositories()).hasSize(1);

		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(true);
		ProfileGitHub withoutCache = service.view(profile(false));
		assertThat(withoutCache.status()).isEqualTo(ProfileGitHubStatus.IDENTITY_MISMATCH);
		assertThat(withoutCache.repositories()).isEmpty();
	}

	@Test
	void 활성_회원이_아니면_부르지_않는다() {
		absent();
		when(members.findById(MEMBER)).thenReturn(Optional.empty());

		assertThat(service.view(profile(false)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verifyNoFetch();
	}

	@Test
	void 잔디_새로고침이_성공하면_쉼과_상관없이_본인_것을_다시_불러온다() {
		absent();
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(true);

		service.onGrassManuallyRefreshed(new GrassManuallyRefreshedEvent(MEMBER));

		verify(budget).reserveCalls(2);
		verify(cache).refresh(MEMBER, 583231L, LOGIN);
	}

	@Test
	void 잔디_새로고침_뒤_갱신은_예산이_없거나_동결이면_부르지_않고_실패해도_예외를_내지_않는다() {
		absent();
		when(budget.reserveCalls(2)).thenReturn(false);
		service.onGrassManuallyRefreshed(new GrassManuallyRefreshedEvent(MEMBER));
		verifyNoFetch();

		when(budget.reserveCalls(2)).thenReturn(true);
		when(freeze.active()).thenReturn(true);
		service.onGrassManuallyRefreshed(new GrassManuallyRefreshedEvent(MEMBER));
		verifyNoFetch();

		when(freeze.active()).thenReturn(false);
		when(cache.refresh(MEMBER, 583231L, LOGIN)).thenThrow(new GrassFetchException(HoldReason.API_ERROR, "실패"));
		assertThatCode(() -> service.onGrassManuallyRefreshed(new GrassManuallyRefreshedEvent(MEMBER)))
				.doesNotThrowAnyException();
	}

}
