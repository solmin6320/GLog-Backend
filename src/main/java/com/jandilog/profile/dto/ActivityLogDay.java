package com.jandilog.profile.dto;

// 활동 내역 그래프의 하루(KST). contributionCount는 오늘 뒤의 날과 잔디 캐시에 없는 날이면 null
public record ActivityLogDay(String date, Integer contributionCount, int recordCount, int commentCount) {
}
