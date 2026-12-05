package com.jandilog.judgment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.jandilog.member.domain.Member;
import com.jandilog.member.repository.MemberRepository;

// 본인 화면 채움의 대상 고르기: 이번 주 주간 활동만, 활성 회원만, 어떤 실패도 화면으로 올리지 않는다
class GrassViewFillServiceTest {

	private static final ZoneId KST = ZoneId.of("Asia/Seoul");
	// 2026-10-14 수요일. 이번 주 월요일은 10-12
	private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-14T03:00:00Z"), KST);
	private static final long MEMBER_ID = 7L;

	private MemberRepository memberRepository;
	private GrassCacheService grassCacheService;
	private GrassViewFillService service;
	private Member member;

	@BeforeEach
	void setUp() {
		memberRepository = mock(MemberRepository.class);
		grassCacheService = mock(GrassCacheService.class);
		service = new GrassViewFillService(memberRepository, grassCacheService, CLOCK);
		member = Member.createActive(1007L, "octocat", "옥토캣", LocalDateTime.of(2026, 1, 1, 0, 0));
		ReflectionTestUtils.setField(member, "id", MEMBER_ID);
		when(memberRepository.findById(MEMBER_ID)).thenReturn(Optional.of(member));
		when(grassCacheService.fillForView(MEMBER_ID, 1007L, "octocat")).thenReturn(true);
	}

	@Test
	void 활성_회원이면_숫자_id와_아이디로_채운다() {
		assertThat(service.fillOwn(MEMBER_ID)).isTrue();

		verify(grassCacheService).fillForView(MEMBER_ID, 1007L, "octocat");
	}

	@Test
	void 활성이_아닌_회원은_부르지_않는다() {
		Member pending = Member.createPending(1008L, "pending", "대기", LocalDateTime.of(2026, 1, 1, 0, 0));
		when(memberRepository.findById(8L)).thenReturn(Optional.of(pending));

		assertThat(service.fillOwn(8L)).isFalse();
		assertThat(service.fillOwn(99L)).isFalse();
		verify(grassCacheService, never()).fillForView(anyLong(), any(), anyString());
	}

	@Test
	void 예외가_나도_화면으로_올리지_않는다() {
		when(memberRepository.findById(MEMBER_ID)).thenThrow(new IllegalStateException("DB 장애 시험"));

		assertThat(service.fillOwn(MEMBER_ID)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "  ", "2026-10-12", " 2026-10-12 "})
	void 이번_주를_볼_때만_채운다(String weekStart) {
		assertThat(service.fillOwnWeek(MEMBER_ID, weekStart)).isTrue();
		assertThat(service.fillOwnWeek(MEMBER_ID, null)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"2026-10-05", "2026-09-28", "2026-10-13", "abc"})
	void 지난_주나_형식이_틀린_주는_채우지_않는다(String weekStart) {
		assertThat(service.fillOwnWeek(MEMBER_ID, weekStart)).isFalse();

		verify(grassCacheService, never()).fillForView(anyLong(), any(), anyString());
	}

}
