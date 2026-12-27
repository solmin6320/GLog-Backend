package com.jandilog.notice.service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.notice.domain.Notice;
import com.jandilog.notice.domain.SystemNoticeKey;
import com.jandilog.notice.repository.NoticeRepository;

// 고정 공지(is_system) 두 건을 system_key마다 한 건씩 보장한다. 마이그레이션이 아니라 앱 기동 때 멱등으로 만든다:
// author_id가 NOT NULL FK라 마이그레이션 시점에는 쓸 수 있는 관리자 회원이 보장되지 않는다
@Service
public class SystemNoticeService {

	record Template(SystemNoticeKey key, String title, String content) {
	}

	// 기능명세서 4장 표 6줄 그대로 ("항목: 규칙")
	static final Template GRASS_RULES = new Template(SystemNoticeKey.GRASS_RULES, "잔디 인정 규칙", String.join("\n",
			"기본 브랜치: 기본 브랜치(main)에 들어간 커밋만 잔디에 표시돼요.",
			"브랜치 작업: 다른 브랜치의 커밋은 머지되기 전까지 표시되지 않아요.",
			"스쿼시 머지: 여러 날의 작업이 머지한 하루로 합쳐져요.",
			"포크 레포: 포크한 레포의 커밋은 표시되지 않아요.",
			"비공개 레포: GitHub 설정에서 비공개 기여 표시를 켜야 반영돼요.",
			"PR · 이슈: PR과 이슈 작성도 기여 1회로 인정돼요."));

	static final Template REPO_COPYRIGHT = new Template(SystemNoticeKey.REPO_COPYRIGHT, "레포 보기와 저작권",
			String.join("\n",
					"보여 주는 것: 회원 본인의 공개 레포와 프로젝트, 회원이 고정한 조직 레포, 회원 프로필에 나온 조직의 공개 레포와 프로젝트만 잔디로그 안에서 읽기 전용으로 보여 줘요. 비공개 레포와 프로젝트는 보여 주지 않아요.",
					"저작권: 코드 · README · 이미지의 저작권은 각 레포 작성자에게 있어요. 잔디로그는 GitHub의 공개 내용을 보여 줄 뿐 권리를 갖지 않아요.",
					"출처와 라이선스: 화면에 원본 레포 링크('GitHub에서 보기')와 라이선스(LICENSE)를 함께 보여요.",
					"다시 쓰기: 코드를 복사하거나 다시 배포할 때는 그 레포의 라이선스를 따라야 해요. 라이선스가 없는 레포는 작성자 허락 없이 다시 배포할 수 없어요.",
					"보관: 서버는 회원 본인 레포의 첫 화면(README와 맨 위 파일 목록)만 보관하고, 다른 파일과 조직 레포 · 프로젝트의 내용은 보관하지 않아요. 본인 레포는 새 푸시가 있으면 다음 날 새로 받고, 매일 공개 여부를 확인해서 GitHub에서 지우거나 비공개로 바꾸면 늦어도 하루 안에 사라져요. 조직 레포와 프로젝트의 내용은 GitHub에서 바로 읽어서, 비공개로 바꾸면 다음에 열 때 보이지 않아요.",
					"내 레포 숨기기: 잔디로그에 보이지 않게 하려면 GitHub에서 그 레포나 프로젝트를 비공개로 바꾸면 돼요. 조직 레포는 그 조직에서 권한이 있는 사람이 바꿀 수 있어요."));

	// 목록은 최신순이라 뒤에 만든 공지가 위에 온다
	static final List<Template> TEMPLATES = List.of(GRASS_RULES, REPO_COPYRIGHT);

	private static final Logger log = LoggerFactory.getLogger(SystemNoticeService.class);

	private final NoticeRepository noticeRepository;
	private final Clock clock;

	public SystemNoticeService(NoticeRepository noticeRepository, Clock clock) {
		this.noticeRepository = noticeRepository;
		this.clock = clock;
	}

	// 없는 고정 공지만 만들고 만든 수를 준다. 이미 있으면 건드리지 않는다(관리자가 고친 문구 보존).
	// 활성 관리자가 아직 없으면 만들지 않는다 (관리자 지정 뒤 다음 기동 때 만든다)
	@Transactional
	public int ensureAllExist() {
		List<Template> missing = TEMPLATES.stream()
				.filter(template -> !noticeRepository.existsBySystemKey(template.key()))
				.toList();
		if (missing.isEmpty()) {
			return 0;
		}
		List<Long> adminIds = noticeRepository.findActiveAdminIds(PageRequest.of(0, 1));
		if (adminIds.isEmpty()) {
			log.warn("활성 관리자가 없어 고정 공지를 만들지 못했어요. 관리자를 지정한 뒤 다시 기동해 주세요.");
			return 0;
		}
		long authorId = adminIds.get(0);
		for (Template template : missing) {
			noticeRepository.saveAndFlush(Notice.createSystem(template.key(), template.title(), template.content(),
					authorId, LocalDateTime.now(clock)));
			log.info("고정 공지를 만들었어요. (key={}, authorId={})", template.key(), authorId);
		}
		return missing.size();
	}

}
