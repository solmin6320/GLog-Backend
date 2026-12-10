package com.jandilog.chat;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.jandilog.chat.domain.ChatMessage;
import com.jandilog.chat.dto.ChatChannelView;
import com.jandilog.chat.dto.ChatMessageView;
import com.jandilog.chat.support.ChatIntegrationTest;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.testsupport.auth.GraphQlHttpClient.GraphQlResponse;

// 팀 채팅 채널: 기본 채널, 팀장 전용 관리, 이름 규칙, 접근, 채널 삭제의 연쇄 삭제 (기능명세서 12장, DB명세서 1-17~1-20·4-4·4-7)
class ChatChannelIntegrationTest extends ChatIntegrationTest {

	// ----- 기본 채널 -----

	@Test
	void 팀을_만들면_일반_채널이_하나_생긴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);

		List<ChatChannelView> channels = channelService.teamChannels(leader, team.id());

		assertThat(channels).extracting(ChatChannelView::name).containsExactly("일반");
		assertThat(channels.get(0).unreadCount()).isZero();
		assertThat(channels.get(0).muted()).isFalse();
		assertThat(channels.get(0).teamId()).isEqualTo(Long.toString(team.id()));
	}

	@Test
	void 팀장은_일반_채널도_이름을_바꾸거나_지울_수_있고_채널이_0개가_될_수_있다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);

		channelService.rename(leader, general, "공지");
		assertThat(channelService.teamChannels(leader, team.id())).extracting(ChatChannelView::name)
				.containsExactly("공지");

		channelService.delete(leader, general);
		assertThat(channelService.teamChannels(leader, team.id())).isEmpty();
	}

	// ----- 팀장 전용 -----

	@Test
	void 채널_만들기_이름_바꾸기_지우기는_팀장만_할_수_있다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long admin = adminMember();
		long general = defaultChannel(leader, team);

		assertApiError(() -> channelService.create(teammate, team.id(), "잡담"), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.rename(teammate, general, "잡담"), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.delete(teammate, general), ErrorCode.FORBIDDEN);
		// 시스템 관리자도 팀원이 아니면 채팅 관리를 할 수 없다
		assertApiError(() -> channelService.create(admin, team.id(), "잡담"), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.delete(admin, general), ErrorCode.FORBIDDEN);

		assertThat(channelService.teamChannels(leader, team.id())).extracting(ChatChannelView::name)
				.containsExactly("일반");
	}

	@Test
	void 팀장을_넘기면_새_팀장이_채널을_관리하고_이전_팀장은_못_한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long next = joinedMember(team);
		leaveService.transferLeadership(leader, team.id(), next);

		assertApiError(() -> channelService.create(leader, team.id(), "잡담"), ErrorCode.FORBIDDEN);
		ChatChannelView created = channelService.create(next, team.id(), "잡담");

		assertThat(created.name()).isEqualTo("잡담");
	}

	// ----- 이름 규칙 -----

	@Test
	void 채널_이름은_앞뒤_빈_칸_글자를_지우고_비었으면_거부한다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);

		assertApiError(() -> channelService.create(leader, team.id(), "   "), ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		assertApiError(() -> channelService.create(leader, team.id(), " ​­﻿"),
				ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);
		assertApiError(() -> channelService.create(leader, team.id(), null), ErrorCode.CHAT_CHANNEL_NAME_REQUIRED);

		ChatChannelView created = channelService.create(leader, team.id(), "　 배포 ​");
		assertThat(created.name()).isEqualTo("배포");
	}

	@Test
	void 채널_이름은_코드포인트로_20자까지다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		String twentyEmoji = "😀".repeat(20);

		assertThat(channelService.create(leader, team.id(), twentyEmoji).name()).isEqualTo(twentyEmoji);
		assertThat(channelService.create(leader, team.id(), "가".repeat(20)).name()).hasSize(20);
		assertApiError(() -> channelService.create(leader, team.id(), "가".repeat(21)), ErrorCode.INVALID_INPUT);
	}

	@Test
	void 같은_팀_안에서는_대소문자만_다른_이름도_중복이다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		CreatedTeam other = chatTeam(leader);
		ChatChannelView backend = channelService.create(leader, team.id(), "Backend");

		assertApiError(() -> channelService.create(leader, team.id(), "backend"),
				ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
		assertApiError(() -> channelService.create(leader, team.id(), "일반"), ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
		assertApiError(() -> channelService.rename(leader, defaultChannel(leader, team), "BACKEND"),
				ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
		// 다른 팀에는 같은 이름을 써도 된다
		assertThat(channelService.create(leader, other.id(), "backend").name()).isEqualTo("backend");
		// 자기 이름의 대소문자만 바꾸는 것은 된다
		assertThat(channelService.rename(leader, Long.parseLong(backend.id()), "BACKEND").name())
				.isEqualTo("BACKEND");
	}

	// ----- 접근 -----

	@Test
	void 채널_목록은_지금_그_팀의_팀원만_본다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long outsider = member();
		long admin = adminMember();
		long left = joinedMember(team);
		leaveService.leave(left, team.id());
		long kicked = joinedMember(team);
		leaveService.kick(leader, team.id(), kicked);

		assertApiError(() -> channelService.teamChannels(outsider, team.id()), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.teamChannels(admin, team.id()), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.teamChannels(left, team.id()), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.teamChannels(kicked, team.id()), ErrorCode.FORBIDDEN);
		assertApiError(() -> channelService.teamChannels(leader, 987_654_321L), ErrorCode.NOT_FOUND);
	}

	@Test
	void 팀원인_관리자는_일반_팀원처럼_채팅을_쓴다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long admin = adminMember();
		joinService.joinByCode(admin, team.inviteCode());
		long general = defaultChannel(leader, team);

		assertThat(channelService.teamChannels(admin, team.id())).hasSize(1);
		assertThat(send(admin, general, "안녕하세요").content()).isEqualTo("안녕하세요");
		assertApiError(() -> channelService.create(admin, team.id(), "잡담"), ErrorCode.FORBIDDEN);
	}

	@Test
	void 팀이_삭제되면_채널은_남지만_아무도_볼_수_없고_레포_연결은_지워진다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long general = defaultChannel(leader, team);
		send(leader, general, "기록");
		insertRepoLink(team.id(), general, leader, "owner/repo");

		leaveService.delete(leader, team.id());

		assertThat(count("select count(*) from chat_channel where id = ?", general)).isEqualTo(1);
		assertThat(count("select count(*) from team_repo_link where team_id = ?", team.id())).isZero();
		assertThat(mongo.count(query("channelId", general), ChatMessage.class)).isEqualTo(1);
		assertApiError(() -> channelService.teamChannels(leader, team.id()), ErrorCode.NOT_FOUND);
		assertApiError(() -> messageService.messages(leader, general, null), ErrorCode.NOT_FOUND);
	}

	// ----- 채널 삭제의 연쇄 삭제 -----

	@Test
	void 채널을_지우면_메시지와_읽음_위치_알림_끄기_레포_연결이_함께_지워진다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long target = Long.parseLong(channelService.create(leader, team.id(), "지울채널").id());
		long keep = defaultChannel(leader, team);
		ChatMessageView top = send(leader, target, "첫 메시지");
		reply(teammate, target, top.id(), "답글");
		send(leader, keep, "남는 메시지");
		channelService.markRead(teammate, target, top.id());
		channelService.setMuted(teammate, target, true);
		insertRepoLink(team.id(), target, leader, "owner/one");
		insertRepoLink(team.id(), keep, leader, "owner/two");

		channelService.delete(leader, target);

		assertThat(count("select count(*) from chat_channel where id = ?", target)).isZero();
		assertThat(count("select count(*) from chat_read_state where channel_id = ?", target)).isZero();
		assertThat(count("select count(*) from chat_channel_mute where channel_id = ?", target)).isZero();
		assertThat(count("select count(*) from team_repo_link where channel_id = ?", target)).isZero();
		assertThat(mongo.count(query("channelId", target), ChatMessage.class)).isZero();
		// 다른 채널은 그대로
		assertThat(count("select count(*) from team_repo_link where channel_id = ?", keep)).isEqualTo(1);
		assertThat(mongo.count(query("channelId", keep), ChatMessage.class)).isEqualTo(1);
		assertApiError(() -> messageService.messages(leader, target, null), ErrorCode.NOT_FOUND);
	}

	// ----- 알림 끄기 -----

	@Test
	void 알림_끄기는_나에게만_적용되고_다시_켤_수_있다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);
		long general = defaultChannel(leader, team);

		assertThat(channelService.setMuted(teammate, general, true).muted()).isTrue();
		assertThat(channelService.setMuted(teammate, general, true).muted()).isTrue();
		assertThat(channelService.teamChannels(leader, team.id()).get(0).muted()).isFalse();
		assertThat(channelService.setMuted(teammate, general, false).muted()).isFalse();
		assertThat(count("select count(*) from chat_channel_mute where channel_id = ?", general)).isZero();

		long outsider = member();
		assertApiError(() -> channelService.setMuted(outsider, general, true), ErrorCode.FORBIDDEN);
	}

	// ----- GraphQL -----

	@Test
	void GraphQL로_채널을_만들고_목록을_읽는다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long teammate = joinedMember(team);

		GraphQlResponse created = gql(leader, """
				mutation($teamId: ID!, $name: String!) {
				  createChatChannel(teamId: $teamId, name: $name) { id name unreadCount muted createdAt }
				}""", Map.of("teamId", Long.toString(team.id()), "name", "잡담"));
		assertGraphQlOk(created);
		assertThat(created.data().path("createChatChannel").path("name").asText()).isEqualTo("잡담");

		GraphQlResponse list = gql(teammate, """
				query($teamId: ID!) { teamChannels(teamId: $teamId) { id name unreadCount muted } }""",
				Map.of("teamId", Long.toString(team.id())));
		assertGraphQlOk(list);
		assertThat(list.data().path("teamChannels").size()).isEqualTo(2);

		GraphQlResponse denied = gql(teammate, """
				mutation($teamId: ID!) { createChatChannel(teamId: $teamId, name: "x") { id } }""",
				Map.of("teamId", Long.toString(team.id())));
		assertGraphQlError(denied, ErrorCode.FORBIDDEN);

		GraphQlResponse duplicate = gql(leader, """
				mutation($teamId: ID!) { createChatChannel(teamId: $teamId, name: "잡담") { id } }""",
				Map.of("teamId", Long.toString(team.id())));
		assertGraphQlError(duplicate, ErrorCode.CHAT_CHANNEL_NAME_DUPLICATE);
	}

	@Test
	void 승인_대기_계정은_채팅_필드를_부를_수_없다() {
		long leader = member();
		CreatedTeam team = chatTeam(leader);
		long pending = pendingMember();

		GraphQlResponse response = gql(pending, """
				query($teamId: ID!) { teamChannels(teamId: $teamId) { id } }""",
				Map.of("teamId", Long.toString(team.id())));

		assertGraphQlError(response, ErrorCode.ACCOUNT_PENDING);
	}

	private void insertRepoLink(long teamId, long channelId, long createdBy, String repo) {
		jdbc.update("""
				insert into team_repo_link (team_id, channel_id, repo_full_name, webhook_secret, created_by, created_at)
				values (?, ?, ?, ?, ?, ?)""", teamId, channelId, repo, "0".repeat(64), createdBy, LocalDateTime.now());
	}

	private static org.springframework.data.mongodb.core.query.Query query(String field, Object value) {
		return org.springframework.data.mongodb.core.query.Query
				.query(org.springframework.data.mongodb.core.query.Criteria.where(field).is(value));
	}

}
