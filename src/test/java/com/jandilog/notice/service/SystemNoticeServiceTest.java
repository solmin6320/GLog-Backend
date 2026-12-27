package com.jandilog.notice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import com.jandilog.notice.domain.Notice;
import com.jandilog.notice.domain.SystemNoticeKey;
import com.jandilog.notice.repository.NoticeRepository;
import com.jandilog.testsupport.auth.MutableClock;

// 고정 공지 두 건: 앱 기동 때 멱등으로 키마다 한 건 보장 (기능명세서 4장, DB명세서 1-15)
@ExtendWith(MockitoExtension.class)
class SystemNoticeServiceTest {

	@Mock
	private NoticeRepository repository;

	private SystemNoticeService service;

	@BeforeEach
	void setUp() {
		MutableClock clock = new MutableClock();
		clock.fixAt(Instant.parse("2026-10-01T03:00:00Z"));
		service = new SystemNoticeService(repository, clock);
	}

	@Test
	void 둘_다_없고_활성_관리자가_있으면_가장_먼저_가입한_관리자를_작성자로_두_건을_만든다() {
		when(repository.findActiveAdminIds(PageRequest.of(0, 1))).thenReturn(List.of(4L));

		assertThat(service.ensureAllExist()).isEqualTo(2);

		ArgumentCaptor<Notice> saved = ArgumentCaptor.forClass(Notice.class);
		verify(repository, times(2)).saveAndFlush(saved.capture());
		assertThat(saved.getAllValues()).extracting(Notice::getSystemKey)
				.containsExactly(SystemNoticeKey.GRASS_RULES, SystemNoticeKey.REPO_COPYRIGHT);
		assertThat(saved.getAllValues()).extracting(Notice::getTitle).containsExactly("잔디 인정 규칙", "레포 보기와 저작권");
		assertThat(saved.getAllValues()).allSatisfy(notice -> {
			assertThat(notice.getAuthorId()).isEqualTo(4L);
			assertThat(notice.isSystem()).isTrue();
			assertThat(notice.isPinned()).isTrue();
			assertThat(notice.getCreatedAt()).isEqualTo(LocalDateTime.of(2026, 10, 1, 12, 0, 0));
			assertThat(notice.getUpdatedAt()).isNull();
		});
	}

	@Test
	void 잔디_인정_규칙만_있으면_저작권_공지만_만든다() {
		when(repository.existsBySystemKey(SystemNoticeKey.GRASS_RULES)).thenReturn(true);
		when(repository.findActiveAdminIds(PageRequest.of(0, 1))).thenReturn(List.of(4L));

		assertThat(service.ensureAllExist()).isEqualTo(1);

		ArgumentCaptor<Notice> saved = ArgumentCaptor.forClass(Notice.class);
		verify(repository).saveAndFlush(saved.capture());
		assertThat(saved.getValue().getSystemKey()).isEqualTo(SystemNoticeKey.REPO_COPYRIGHT);
	}

	@Test
	void 둘_다_있으면_아무것도_하지_않는다() {
		when(repository.existsBySystemKey(any())).thenReturn(true);

		assertThat(service.ensureAllExist()).isZero();

		verify(repository, never()).findActiveAdminIds(any());
		verify(repository, never()).saveAndFlush(any());
	}

	@Test
	void 활성_관리자가_없으면_만들지_않는다() {
		when(repository.findActiveAdminIds(PageRequest.of(0, 1))).thenReturn(List.of());

		assertThat(service.ensureAllExist()).isZero();

		verify(repository, never()).saveAndFlush(any());
	}

	@Test
	void 공지_내용은_기능명세서_4장_잔디_인정_규칙_6줄_해요체다() {
		assertThat(SystemNoticeService.GRASS_RULES.content().split("\n")).containsExactly(
				"기본 브랜치: 기본 브랜치(main)에 들어간 커밋만 잔디에 표시돼요.",
				"브랜치 작업: 다른 브랜치의 커밋은 머지되기 전까지 표시되지 않아요.",
				"스쿼시 머지: 여러 날의 작업이 머지한 하루로 합쳐져요.",
				"포크 레포: 포크한 레포의 커밋은 표시되지 않아요.",
				"비공개 레포: GitHub 설정에서 비공개 기여 표시를 켜야 반영돼요.",
				"PR · 이슈: PR과 이슈 작성도 기여 1회로 인정돼요.");
	}

	@Test
	void 저작권_공지_내용은_기능명세서_4장_레포_보기와_저작권_6줄이다() {
		assertThat(SystemNoticeService.REPO_COPYRIGHT.content().split("\n")).containsExactly(
				"보여 주는 것: 회원 본인의 공개 레포와 프로젝트, 회원이 고정한 조직 레포, 회원 프로필에 나온 조직의 공개 레포와 프로젝트만 잔디로그 안에서 읽기 전용으로 보여 줘요. 비공개 레포와 프로젝트는 보여 주지 않아요.",
				"저작권: 코드 · README · 이미지의 저작권은 각 레포 작성자에게 있어요. 잔디로그는 GitHub의 공개 내용을 보여 줄 뿐 권리를 갖지 않아요.",
				"출처와 라이선스: 화면에 원본 레포 링크('GitHub에서 보기')와 라이선스(LICENSE)를 함께 보여요.",
				"다시 쓰기: 코드를 복사하거나 다시 배포할 때는 그 레포의 라이선스를 따라야 해요. 라이선스가 없는 레포는 작성자 허락 없이 다시 배포할 수 없어요.",
				"보관: 서버는 회원 본인 레포의 첫 화면(README와 맨 위 파일 목록)만 보관하고, 다른 파일과 조직 레포 · 프로젝트의 내용은 보관하지 않아요. 본인 레포는 새 푸시가 있으면 다음 날 새로 받고, 매일 공개 여부를 확인해서 GitHub에서 지우거나 비공개로 바꾸면 늦어도 하루 안에 사라져요. 조직 레포와 프로젝트의 내용은 GitHub에서 바로 읽어서, 비공개로 바꾸면 다음에 열 때 보이지 않아요.",
				"내 레포 숨기기: 잔디로그에 보이지 않게 하려면 GitHub에서 그 레포나 프로젝트를 비공개로 바꾸면 돼요. 조직 레포는 그 조직에서 권한이 있는 사람이 바꿀 수 있어요.");
	}

}
