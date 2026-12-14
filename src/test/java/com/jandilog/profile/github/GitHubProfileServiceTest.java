package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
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
import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.profile.dto.ProfileView;

// 프로필의 GitHub 정보: 캐시가 없을 때만 한 번 부르고, 5초 시한·동시 2개·실패 쉼·시간당 예산을 지킨다
class GitHubProfileServiceTest {

	private static final long MEMBER = 7L;
	private static final String LOGIN = "user7";

	private final GitHubProfileCacheService cache = mock(GitHubProfileCacheService.class);
	private final MemberRepository members = mock(MemberRepository.class);
	private final GrassAutoRefreshService budget = mock(GrassAutoRefreshService.class);
	private final ExecutorService executor = GitHubProfileService.newExecutor();
	private final GitHubProfileService service = new GitHubProfileService(cache, members, budget, executor,
			Duration.ofSeconds(5));

	private static final GitHubProfileSnapshot SNAPSHOT = new GitHubProfileSnapshot(MEMBER, "2026-12-14T06:00:00",
			GitHubProfileCacheServiceTest.data());

	@AfterEach
	void stop() {
		executor.shutdownNow();
	}

	private static ProfileView profile(boolean mine) {
		return new ProfileView(MEMBER, "회원7", LOGIN, null, mine);
	}

	private static Member member() {
		Member member = Member.createActive(583231L, LOGIN, "회원7", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER);
		return member;
	}

	private void absent() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));
		when(members.findById(MEMBER)).thenReturn(Optional.of(member()));
		when(budget.reserveCalls(2)).thenReturn(true);
	}

	@Test
	void 캐시가_있으면_그대로_주고_GitHub를_부르지_않는다() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT, SNAPSHOT));

		ProfileGitHub github = service.view(profile(false));

		assertThat(github.status()).isEqualTo(ProfileGitHubStatus.OK);
		assertThat(github.fetchedAt()).isEqualTo("2026-12-14T06:00:00");
		assertThat(github.repositories()).hasSize(1);
		assertThat(github.repositoryCount()).isEqualTo(1);
		assertThat(github.projectsStatus()).isEqualTo(GitHubSectionStatus.NO_PERMISSION);
		verify(cache, never()).refresh(anyLong(), org.mockito.ArgumentMatchers.any(), anyString());
		verify(budget, never()).reserveCalls(org.mockito.ArgumentMatchers.anyInt());
	}

	@Test
	void 캐시가_없으면_본인이든_남이든_한_번_불러_바로_보여준다() {
		absent();
		when(cache.refresh(MEMBER, 583231L, LOGIN)).thenReturn(SNAPSHOT);

		assertThat(service.view(profile(false)).status()).isEqualTo(ProfileGitHubStatus.OK);
		assertThat(service.view(profile(true)).repositories()).hasSize(1);

		verify(cache, times(2)).refresh(MEMBER, 583231L, LOGIN);
		verify(budget, times(2)).reserveCalls(2);
	}

	@Test
	void Redis를_읽지_못하면_부르지_않고_NOT_LOADED() {
		when(cache.lookup(MEMBER)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.UNREADABLE, null));

		ProfileGitHub github = service.view(profile(true));

		assertThat(github.status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
		assertThat(github.repositories()).isEmpty();
		assertThat(github.repositoryCount()).isNull();
		assertThat(github.fetchedAt()).isNull();
		assertThat(github.organizationsStatus()).isEqualTo(GitHubSectionStatus.NOT_LOADED);
		assertThat(github.projectsStatus()).isEqualTo(GitHubSectionStatus.NOT_LOADED);
		verify(cache, never()).refresh(anyLong(), org.mockito.ArgumentMatchers.any(), anyString());
	}

	@Test
	void 실패_뒤_쉬는_동안은_부르지_않는다() {
		absent();
		when(cache.inCooldown(MEMBER, LOGIN)).thenReturn(true);

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verify(budget, never()).reserveCalls(2);
		verify(cache, never()).refresh(anyLong(), org.mockito.ArgumentMatchers.any(), anyString());
	}

	@Test
	void 조회가_실패하면_NOT_LOADED로_답한다() {
		absent();
		when(cache.refresh(MEMBER, 583231L, LOGIN))
				.thenThrow(new GrassFetchException(HoldReason.API_ERROR, 502, "GitHub 응답 상태 502", null));

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
	}

	@Test
	void 시간당_예산이_모자라면_부르지_않는다() {
		absent();
		when(budget.reserveCalls(2)).thenReturn(false);

		assertThat(service.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verify(cache, never()).refresh(anyLong(), org.mockito.ArgumentMatchers.any(), anyString());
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
	void 없는_회원이면_부르지_않는다() {
		absent();
		when(members.findById(MEMBER)).thenReturn(Optional.empty());

		assertThat(service.view(profile(false)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		verify(cache, never()).refresh(anyLong(), org.mockito.ArgumentMatchers.any(), anyString());
	}

	@Test
	void 시한을_넘기면_NOT_LOADED로_먼저_답하고_도는_동안_같은_회원은_다시_부르지_않는다() throws Exception {
		absent();
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch finished = new CountDownLatch(1);
		when(cache.refresh(MEMBER, 583231L, LOGIN)).thenAnswer(invocation -> {
			release.await(5, TimeUnit.SECONDS);
			finished.countDown();
			return SNAPSHOT;
		});
		GitHubProfileService shortWait = new GitHubProfileService(cache, members, budget, executor,
				Duration.ofMillis(100));

		long started = System.nanoTime();
		assertThat(shortWait.view(profile(false)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);
		assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2));
		assertThat(shortWait.view(profile(true)).status()).isEqualTo(ProfileGitHubStatus.NOT_LOADED);

		release.countDown();
		assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
		verify(cache, times(1)).refresh(MEMBER, 583231L, LOGIN);
		verify(budget, times(1)).reserveCalls(2);
	}

	@Test
	void 서버_전체_동시_조회는_2개까지이고_넘치면_잡은_예산을_돌려준다() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		when(budget.reserveCalls(2)).thenReturn(true);
		for (long id : List.of(1L, 2L, 3L)) {
			Member member = Member.createActive(1000L + id, "user" + id, "회원" + id, LocalDateTime.of(2026, 1, 1, 0, 0));
			ReflectionTestUtils.setField(member, "id", id);
			when(members.findById(id)).thenReturn(Optional.of(member));
			when(cache.lookup(id)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.ABSENT, null));
			when(cache.refresh(id, 1000L + id, "user" + id)).thenAnswer(invocation -> {
				release.await(5, TimeUnit.SECONDS);
				return SNAPSHOT;
			});
		}
		GitHubProfileService shortWait = new GitHubProfileService(cache, members, budget, executor,
				Duration.ofMillis(100));

		shortWait.view(new ProfileView(1L, "회원1", "user1", null, false));
		shortWait.view(new ProfileView(2L, "회원2", "user2", null, false));
		shortWait.view(new ProfileView(3L, "회원3", "user3", null, false));
		release.countDown();

		verify(budget, times(3)).reserveCalls(2);
		verify(budget, times(1)).releaseCalls(2);
		verify(cache, never()).refresh(3L, 1003L, "user3");
	}

}
