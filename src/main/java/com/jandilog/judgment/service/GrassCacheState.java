package com.jandilog.judgment.service;

// 잔디 캐시 키의 상태. 화면 채움·기동 보충은 ABSENT일 때만 GitHub를 부른다(Redis 장애면 부르지 않는다)
public enum GrassCacheState {
	PRESENT,
	// 키가 없거나 값이 깨져 다시 채워야 함
	ABSENT,
	// Redis를 읽지 못함
	UNREADABLE
}
