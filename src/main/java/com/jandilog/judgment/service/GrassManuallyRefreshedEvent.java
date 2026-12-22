package com.jandilog.judgment.service;

// 잔디 [새로고침]이 성공하면 낸다. 프로필 GitHub 정보가 받아 본인 것을 다시 불러온다 (2026-12-14 사용자 결정)
public record GrassManuallyRefreshedEvent(long memberId) {
}
