package com.jandilog.chat.github.dto;

// 레포 연결 한 건 (팀장 전용). 웹훅 비밀값은 평문으로 다시 보여 준다 (2026-12-10 사용자 결정)
public record TeamRepoLinkResponse(String id, String repoFullName, TeamRepoLinkChannel channel, String webhookUrl,
		String webhookSecret, String createdAt) {

	// 봇 메시지가 올라갈 채널
	public record TeamRepoLinkChannel(String id, String name) {
	}

}
