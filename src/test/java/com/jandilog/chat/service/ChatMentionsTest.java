package com.jandilog.chat.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

// 본문 멘션 찾기 (기능명세서 12장 구현 결정 '멘션')
class ChatMentionsTest {

	@Test
	void 아이디는_소문자로_모으고_중복은_하나로_센다() {
		ChatMentions mentions = ChatMentions.parse("@Alice 안녕 @alice, @bob-dev님 확인");

		assertThat(mentions.logins()).containsExactlyInAnyOrder("alice", "bob-dev");
		assertThat(mentions.all()).isFalse();
	}

	@Test
	void 전체와_all은_전체_멘션이다() {
		assertThat(ChatMentions.parse("@전체 회의").all()).isTrue();
		assertThat(ChatMentions.parse("(@All) 회의").all()).isTrue();
		assertThat(ChatMentions.parse("@all").logins()).isEmpty();
	}

	@Test
	void 이메일이나_단어_중간의_골뱅이는_멘션이_아니다() {
		ChatMentions mentions = ChatMentions.parse("mail@alice.com a@전체 x@all");

		assertThat(mentions.logins()).isEmpty();
		assertThat(mentions.all()).isFalse();
	}

	@Test
	void all로_시작하는_다른_아이디는_전체_멘션이_아니다() {
		ChatMentions mentions = ChatMentions.parse("@allison @all-team");

		assertThat(mentions.all()).isFalse();
		assertThat(mentions.logins()).containsExactlyInAnyOrder("allison", "all-team");
	}

	@Test
	void 하이픈으로_시작하거나_39자를_넘는_아이디는_찾지_않는다() {
		assertThat(ChatMentions.parse("@-bad").logins()).isEmpty();
		assertThat(ChatMentions.parse("@" + "a".repeat(40)).logins()).isEmpty();
		assertThat(ChatMentions.parse("@" + "a".repeat(39)).logins()).containsExactly("a".repeat(39));
	}

}
