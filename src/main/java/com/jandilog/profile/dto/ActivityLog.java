package com.jandilog.profile.dto;

import java.util.List;

// 활동 내역 그래프 (기능명세서 8장, 2026-12-14 사용자 결정). from~to는 기간 경계, days는 그 사이 하루씩 날짜 오름차순.
// grassStatus·contributionsHidden은 프로필 잔디 상태와 같은 규칙이고 grassFetchedAt은 캐시가 없으면 null
public record ActivityLog(ActivityPeriod period, String from, String to, String today, List<ActivityLogDay> days,
		ProfileGrassStatus grassStatus, boolean contributionsHidden, String grassFetchedAt) {
}
