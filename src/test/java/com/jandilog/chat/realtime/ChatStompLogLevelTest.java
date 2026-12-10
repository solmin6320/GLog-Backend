package com.jandilog.chat.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.core.spi.FilterReply;

// 닫힌 세션·거부한 프레임의 STOMP 처리 실패 로그는 ERROR로 남기지 않는다 (C-11)
class ChatStompLogLevelTest {

	private final ChatStompLogLevel.DowngradeFilter filter = new ChatStompLogLevel.DowngradeFilter();
	private final Logger handlerLogger = ((LoggerContext) LoggerFactory.getILoggerFactory())
			.getLogger(ChatStompLogLevel.HANDLER_LOGGER);

	@Test
	void 닫힌_세션과_거부한_프레임의_ERROR_로그는_막는다() {
		assertThat(decide(Level.ERROR,
				"Failed to send message to MessageChannel in session abc:Unknown session: abc"))
				.isEqualTo(FilterReply.DENY);
		assertThat(decide(Level.ERROR, "Failed to send message to MessageChannel in session abc:권한 없음"))
				.isEqualTo(FilterReply.DENY);
	}

	@Test
	void 그_밖의_로그는_그대로_둔다() {
		assertThat(decide(Level.ERROR, "Failed to send message to MessageChannel in session abc:다른 오류"))
				.isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(Level.ERROR, "Failed to parse TextMessage payload")).isEqualTo(FilterReply.NEUTRAL);
		assertThat(decide(Level.WARN, "Failed to send message to MessageChannel in session abc:Unknown session: abc"))
				.isEqualTo(FilterReply.NEUTRAL);
		Logger other = ((LoggerContext) LoggerFactory.getILoggerFactory()).getLogger("com.jandilog.Other");
		assertThat(filter.decide(null, other, Level.ERROR,
				"Failed to send message to MessageChannel in session abc:Unknown session: abc", null, null))
				.isEqualTo(FilterReply.NEUTRAL);
	}

	private FilterReply decide(Level level, String message) {
		return filter.decide(null, handlerLogger, level, message, null, null);
	}

}
