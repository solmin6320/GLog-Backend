package com.jandilog.notice.domain;

// 고정 공지 구분. notice.system_key CHECK와 1:1 (V11, 기능명세서 4장)
public enum SystemNoticeKey {
	// 잔디 인정 규칙
	GRASS_RULES,
	// 레포 보기와 저작권
	REPO_COPYRIGHT
}
