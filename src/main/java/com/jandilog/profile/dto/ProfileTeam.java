package com.jandilog.profile.dto;

// 프로필의 소속 팀 카드 (PR-01 ⑫). 공개 팀만 나오고 비공개 팀은 목록에서 아예 빠진다 (기능명세서 2·8장).
// isLeader는 프로필 주인 기준. imageToken은 imageUrl을 만드는 데만 쓴다. 팀원 수와 이번 주 요약은 요청한 필드만 따로 채운다
public record ProfileTeam(Long id, String name, String description, boolean isLeader, String imageToken) {
}
