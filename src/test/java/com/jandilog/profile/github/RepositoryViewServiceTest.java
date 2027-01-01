package com.jandilog.profile.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.jandilog.judgment.service.GrassCacheState;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

// 레포 첫 화면 · 레포 정보 조회의 아이디 변경과 Redis 장애
class RepositoryViewServiceTest {

	private final MemberRepository members = mock(MemberRepository.class);
	private final GitHubProfileCacheService profiles = mock(GitHubProfileCacheService.class);
	private final RepositoryViewCacheService views = mock(RepositoryViewCacheService.class);
	private final RepositoryInfoCacheService infos = mock(RepositoryInfoCacheService.class);
	private final RepositoryViewService service = new RepositoryViewService(members, profiles, views, infos);

	@BeforeEach
	void setUp() {
		Member member = mock(Member.class);
		when(member.getId()).thenReturn(1L);
		when(member.getStatus()).thenReturn(MemberStatus.ACTIVE);
		when(member.getGithubLogin()).thenReturn("octocat");
		when(members.findById(1L)).thenReturn(Optional.of(member));
		GitHubProfileData data = new GitHubProfileData(
				List.of(RepositoryViewHttpClientTest.repository("open", false, null)), 1, List.of(),
				GitHubSectionStatus.OK, List.of(), GitHubSectionStatus.OK, List.of(), 0);
		when(profiles.lookup(1)).thenReturn(new GitHubProfileCacheService.Lookup(GrassCacheState.PRESENT,
				new GitHubProfileSnapshot(1, "2026-12-15T06:00:00", data)));
	}

	@Test
	void 아이디가_바뀐_회원은_주소와_내용_없이_IDENTITY_MISMATCH다() {
		when(profiles.identityMismatch(1, "octocat")).thenReturn(true);

		RepositoryView view = service.view("1", "open");

		assertThat(view.status()).isEqualTo(RepositoryViewStatus.IDENTITY_MISMATCH);
		assertThat(view.url()).isNull();
		assertThat(view.nameWithOwner()).isNull();
		verify(profiles, never()).lookup(anyLong());
		assertThat(service.info("1", "open")).isNull();
		verifyNoInteractions(views, infos);
	}

	@Test
	void Redis를_읽지_못하면_NOT_LOADED다() {
		when(views.find(1, "open")).thenThrow(new RedisConnectionFailureException("down"));

		assertThat(service.view("1", "open").status()).isEqualTo(RepositoryViewStatus.NOT_LOADED);
	}

	@Test
	void 레포_정보를_읽지_못하면_null이고_첫_화면_캐시는_읽지_않는다() {
		when(infos.find(1, "octocat/open")).thenThrow(new RedisConnectionFailureException("down"));

		assertThat(service.info("1", "open")).isNull();
		verifyNoInteractions(views);
	}

	@Test
	void 다른_주인_이름으로_저장된_캐시는_쓰지_않는다() {
		when(views.find(1, "open")).thenReturn(Optional.of(new RepositoryViewSnapshot("oldname/open", null,
				"2026-12-15T06:05:00", RepositoryFirstView.empty("main"))));

		assertThat(service.view("1", "open").status()).isEqualTo(RepositoryViewStatus.NOT_LOADED);
	}

}
