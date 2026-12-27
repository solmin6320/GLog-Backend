package com.jandilog.profile.dto;

import java.util.List;

// 활동 내역 그래프 (기능명세서 8장, 2026-12-14 사용자 결정). from~to는 기간 경계, days는 그 사이 하루씩 날짜 오름차순.
// THIS_YEAR는 days 대신 months(1월~이번 달)만 채우고, 나머지 기간은 months가 비어 있다.
// grassRefreshing은 본인이 볼 때 뒤에서 잔디를 다시 불러오는 중인가
// grassStatus·contributionsHidden은 프로필 잔디 상태와 같은 규칙이고 grassFetchedAt은 캐시가 없으면 null.
// joinedOn은 GitHub 가입일이고 전체 이력 캐시를 쓰지 못했으면 null (ProfileGrass와 같은 값)
public record ActivityLog(ActivityPeriod period, String from, String to, String today, String joinedOn,
		List<ActivityLogDay> days, List<ActivityLogMonth> months, ProfileGrassStatus grassStatus,
		boolean contributionsHidden, String grassFetchedAt, boolean grassRefreshing) {
}
