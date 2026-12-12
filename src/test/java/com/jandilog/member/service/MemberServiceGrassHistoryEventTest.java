package com.jandilog.member.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.common.config.AdminProperties;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

// 로그인하면 프로필 잔디 전체 이력 채우기 이벤트를 낸다. 거절 계정은 내지 않는다 (2026-12-12 사용자 결정)
class MemberServiceGrassHistoryEventTest {

	private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 12, 21, 0);

	private final MemberRepository memberRepository = mock(MemberRepository.class);
	private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
	private final MemberService service = new MemberService(memberRepository,
			Clock.fixed(Instant.parse("2026-12-12T12:00:00Z"), ZoneId.of("Asia/Seoul")), new AdminProperties(""),
			publisher);

	@Test
	@DisplayName("새 회원이 처음 로그인하면 그 회원의 전체 이력 채우기 이벤트를 낸다")
	void newMemberPublishesFillEvent() {
		when(memberRepository.findByGithubId(100L)).thenReturn(Optional.empty());
		when(memberRepository.saveAndFlush(any(Member.class))).thenAnswer(invocation -> {
			Member saved = invocation.getArgument(0);
			ReflectionTestUtils.setField(saved, "id", 7L);
			return saved;
		});

		service.loginWithGithub(100L, "octo", "옥토", null);

		assertThat(fillEvents()).containsExactly(new GrassHistoryFillRequestedEvent(7L, 100L, "octo"));
	}

	@Test
	@DisplayName("기존 회원이 로그인하면 바뀐 아이디로 이벤트를 낸다")
	void existingMemberPublishesFillEventWithNewLogin() {
		Member member = withId(Member.createActive(100L, "old-login", "옥토", NOW), 7L);
		when(memberRepository.findByGithubId(100L)).thenReturn(Optional.of(member));

		service.loginWithGithub(100L, "new-login", "옥토", null);

		assertThat(fillEvents()).containsExactly(new GrassHistoryFillRequestedEvent(7L, 100L, "new-login"));
	}

	@Test
	@DisplayName("가입 거절 회원의 로그인은 이벤트를 내지 않는다")
	void rejectedMemberPublishesNoFillEvent() {
		Member member = withId(Member.createPending(100L, "octo", "옥토", NOW), 7L);
		ReflectionTestUtils.setField(member, "status", MemberStatus.REJECTED);
		when(memberRepository.findByGithubId(100L)).thenReturn(Optional.of(member));

		service.loginWithGithub(100L, "octo", "옥토", null);

		assertThat(fillEvents()).isEmpty();
	}

	private List<GrassHistoryFillRequestedEvent> fillEvents() {
		ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
		verify(publisher, org.mockito.Mockito.atLeast(0)).publishEvent(captor.capture());
		return captor.getAllValues().stream()
				.filter(GrassHistoryFillRequestedEvent.class::isInstance)
				.map(GrassHistoryFillRequestedEvent.class::cast)
				.toList();
	}

	private static Member withId(Member member, long id) {
		ReflectionTestUtils.setField(member, "id", id);
		return member;
	}

}
