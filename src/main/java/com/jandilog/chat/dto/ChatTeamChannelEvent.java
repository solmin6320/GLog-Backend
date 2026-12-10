package com.jandilog.chat.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

// 팀 채널 소식 토픽(/topic/teams/{teamId}/channels)으로 내보내는 채널 생성·이름 변경·삭제.
// 삭제는 name·createdAt이 없다
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatTeamChannelEvent(String type, String teamId, String channelId, String name, String createdAt) {

	public static final String CHANNEL_CREATED = "CHANNEL_CREATED";
	public static final String CHANNEL_RENAMED = "CHANNEL_RENAMED";
	public static final String CHANNEL_DELETED = "CHANNEL_DELETED";

}
