package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.jandilog.judgment.repository.JudgmentSourceRepository;
import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;
import com.jandilog.judgment.service.GrassMondayFreeze;
import com.jandilog.profile.github.RepositoryFetchException.Kind;
import com.jandilog.profile.github.RepositoryInfoRefreshService.Summary;

// 새벽 레포 정보 갱신: 실패한 회원 건너뛰기, 한도 멈춤, 월요일 동결
class RepositoryInfoRefreshServiceTest {

	private final JudgmentSourceRepository sources = mock(JudgmentSourceRepository.class);
	private final RepositoryInfoCacheService cache = mock(RepositoryInfoCacheService.class);
	private final RepositoryInfoClient client = mock(RepositoryInfoClient.class);
	private final GrassMondayFreeze freeze = mock(GrassMondayFreeze.class);
	private final RepositoryInfoRefreshService service = new RepositoryInfoRefreshService(sources, cache, client,
			freeze);

	@BeforeEach
	void setUp() {
		when(sources.findActiveMembers()).thenReturn(List.of(new MemberRef(1, "a", 100L), new MemberRef(2, "b", 200L),
				new MemberRef(3, "c", 300L)));
		when(client.fetch(any(), any())).thenReturn(Map.of());
	}

	@Test
	void 한_회원이_실패해도_이전_캐시를_두고_나머지를_받는다() {
		when(client.fetch(100L, "a")).thenThrow(new RepositoryFetchException(Kind.FAILED, "502"));
		org.mockito.Mockito.doThrow(new RedisConnectionFailureException("down")).when(cache).replaceAll(eq(2L), any());

		assertThat(service.refreshAll()).isEqualTo(new Summary(3, 1, 2));
		verify(cache, never()).delete(anyLong());
		verify(cache, never()).replaceAll(eq(1L), any());
		verify(cache).replaceAll(3, Map.of());
	}

	@Test
	void 아이디의_주인이_다르면_캐시를_지운다() {
		when(client.fetch(100L, "a")).thenThrow(new RepositoryFetchException(Kind.GONE, "다른 계정"));

		assertThat(service.refreshAll()).isEqualTo(new Summary(3, 2, 1));
		verify(cache).delete(1);
	}

	@Test
	void GitHub_한도나_토큰_문제면_나머지를_부르지_않는다() {
		when(client.fetch(200L, "b")).thenThrow(new RepositoryFetchException(Kind.STOP, "한도"));

		assertThat(service.refreshAll()).isEqualTo(new Summary(3, 1, 1));
		verify(client, never()).fetch(300L, "c");
	}

	@Test
	void 월요일_동결_구간에는_부르지_않는다() {
		when(freeze.active()).thenReturn(true);

		assertThat(service.refreshAll()).isEqualTo(new Summary(3, 0, 0));
		verifyNoInteractions(client, cache);
	}

}
