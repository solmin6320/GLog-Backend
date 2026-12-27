package com.jandilog.team.service;

// 팀이 삭제됨. 커밋 뒤 채팅 첨부와 팀 이미지(S3)를 정리하는 데 쓴다
public record TeamDeletedEvent(long teamId) {
}
