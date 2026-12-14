package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jandilog.judgment.domain.HoldReason;
import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.judgment.service.GrassFetchException;
import com.jandilog.testsupport.auth.MutableClock;

// 프로필 GitHub 캐시(Redis githubprofile:{memberId}, TTL 26시간)와 실패 기록(10분 쉼, 아이디 변경)
class GitHubProfileCacheServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	private static final long MEMBER = 7L;
	private static final String LOGIN = "octocat";

	@SuppressWarnings("unchecked")
	private final ValueOperations<String, String> values = mock(ValueOperations.class);
	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
	private final MutableClock clock = new MutableClock();
	private final ObjectMapper objectMapper = new ObjectMapper();
	private final AtomicInteger calls = new AtomicInteger();
	private volatile RuntimeException failure;
	private GitHubProfileCacheService service;

	static GitHubProfileData data() {
		return new GitHubProfileData(
				List.of(new GitHubRepository("octocat/open", "open", "https://github.com/octocat/open", "설명", "Java",
						"#b07219", 3, 1, true, "2026-12-02T00:30:00")),
				1, List.of(), GitHubSectionStatus.OK,
				List.of(new GitHubOrganization("jandi-org", "https://github.com/jandi-org", null)),
				GitHubSectionStatus.NO_PERMISSION, List.of(), 5);
	}

	@BeforeEach
	void setUp() {
		clock.fixAt(LocalDateTime.of(2026, 12, 14, 6, 0).atZone(KST).toInstant());
		when(redis.opsForValue()).thenReturn(values);
		service = new GitHubProfileCacheService(redis, (githubId, login) -> {
			calls.incrementAndGet();
			if (failure != null) {
				throw failure;
			}
			return data();
		}, clock, objectMapper);
	}

	@Test
	void 갱신하면_githubprofile_키에_26시간으로_저장하고_다시_읽으면_같은_값이다() {
		GitHubProfileSnapshot stored = service.refresh(MEMBER, 583231L, LOGIN);

		ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
		verify(values).set(eq("githubprofile:7"), json.capture(), eq(Duration.ofHours(26)));
		assertThat(stored.fetchedAt()).isEqualTo("2026-12-14T06:00:00");
		assertThat(json.getValue()).contains("\"isFork\":true").contains("\"projectsStatus\":\"NO_PERMISSION\"");
		// Projects를 불러오지 못했으면 공개 수는 null로 둔다
		assertThat(stored.data().projectCount()).isNull();

		when(values.get("githubprofile:7")).thenReturn(json.getValue());
		GitHubProfileCacheService.Lookup lookup = service.lookup(MEMBER);
		assertThat(lookup.state()).isEqualTo(GrassCacheState.PRESENT);
		assertThat(lookup.snapshot()).isEqualTo(stored);
	}

	@Test
	void 키가_없거나_깨졌거나_다른_회원_값이면_ABSENT이고_Redis_장애면_UNREADABLE() {
		assertThat(service.lookup(MEMBER).state()).isEqualTo(GrassCacheState.ABSENT);

		when(values.get("githubprofile:7")).thenReturn("{broken");
		assertThat(service.lookup(MEMBER).state()).isEqualTo(GrassCacheState.ABSENT);

		when(values.get("githubprofile:7")).thenReturn("{\"memberId\":7,\"fetchedAt\":null,\"data\":null}");
		assertThat(service.lookup(MEMBER).state()).isEqualTo(GrassCacheState.ABSENT);

		when(values.get("githubprofile:7")).thenReturn("{\"memberId\":8,\"fetchedAt\":\"2026-12-14T06:00:00\","
				+ "\"data\":{\"repositories\":[],\"repositoryCount\":0,\"pinnedRepositories\":[],"
				+ "\"organizationsStatus\":\"OK\",\"organizations\":[],\"projectsStatus\":\"OK\",\"projects\":[]}}");
		assertThat(service.lookup(MEMBER).state()).isEqualTo(GrassCacheState.ABSENT);

		when(values.get("githubprofile:7")).thenThrow(new RedisConnectionFailureException("down"));
		assertThat(service.lookup(MEMBER).state()).isEqualTo(GrassCacheState.UNREADABLE);
	}

	@Test
	void 실패하면_저장하지_않고_같은_아이디는_10분_쉰다() {
		failure = new GrassFetchException(HoldReason.API_ERROR, 502, "GitHub 응답 상태 502", null);

		assertThat(catchThrowable(() -> service.refresh(MEMBER, 583231L, LOGIN)))
				.isInstanceOf(GrassFetchException.class);

		verify(values, never()).set(anyString(), anyString(), any(Duration.class));
		assertThat(service.inCooldown(MEMBER, LOGIN)).isTrue();
		assertThat(service.inCooldown(MEMBER, "renamed")).isFalse();
		assertThat(service.identityMismatch(MEMBER, LOGIN)).isFalse();

		clock.fixAt(clock.instant().plus(Duration.ofMinutes(10)));
		assertThat(service.inCooldown(MEMBER, LOGIN)).isFalse();
	}

	@Test
	void 아이디의_주인이_다르면_저장하지_않고_그_아이디에_IDENTITY_MISMATCH를_남긴다() {
		failure = new GrassFetchException(HoldReason.IDENTITY_MISMATCH, "다른 계정");

		catchThrowable(() -> service.refresh(MEMBER, 583231L, LOGIN));

		verify(values, never()).set(anyString(), anyString(), any(Duration.class));
		assertThat(service.identityMismatch(MEMBER, LOGIN)).isTrue();
		// 다시 로그인해 아이디가 바뀌면 없는 것으로 본다
		assertThat(service.identityMismatch(MEMBER, "renamed")).isFalse();

		failure = null;
		service.refresh(MEMBER, 583231L, LOGIN);
		assertThat(service.identityMismatch(MEMBER, LOGIN)).isFalse();
	}

	@Test
	void 예기치_못한_오류는_API_ERROR로_바꾸고_쉰다() {
		failure = new IllegalStateException("boom");

		Throwable thrown = catchThrowable(() -> service.refresh(MEMBER, 583231L, LOGIN));

		assertThat(((GrassFetchException) thrown).getReason()).isEqualTo(HoldReason.API_ERROR);
		assertThat(service.inCooldown(MEMBER, LOGIN)).isTrue();
	}

	@Test
	void 저장이_실패해도_받은_값은_돌려준다() {
		org.mockito.Mockito.doThrow(new RedisConnectionFailureException("down")).when(values)
				.set(anyString(), anyString(), any(Duration.class));

		assertThat(service.refresh(MEMBER, 583231L, LOGIN).data()).isEqualTo(data());
		assertThat(calls).hasValue(1);
	}

}
