package com.jandilog.chat.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.StompSubProtocolHandler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import jakarta.annotation.PostConstruct;

// StompSubProtocolHandler가 닫힌 세션(Unknown session)과 거부한 프레임마다 남기는 ERROR 로그를 DEBUG로 낮춘다 (C-11)
@Component
class ChatStompLogLevel {

	private static final Logger log = LoggerFactory.getLogger(ChatStompLogLevel.class);

	static final String HANDLER_LOGGER = StompSubProtocolHandler.class.getName();
	static final String SEND_FAILED_PREFIX = "Failed to send message to MessageChannel in session ";

	@PostConstruct
	void install() {
		if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context
				&& context.getTurboFilterList().stream().noneMatch(DowngradeFilter.class::isInstance)) {
			context.addTurboFilter(new DowngradeFilter());
		}
	}

	// 예상된 실패인가: 이미 정리된 세션의 프레임, 인터셉터가 거부한 프레임
	static boolean isExpected(String message) {
		if (message == null || !message.startsWith(SEND_FAILED_PREFIX)) {
			return false;
		}
		return message.contains(":Unknown session: ") || message.endsWith(":" + ChatStompInterceptor.DENIED_MESSAGE);
	}

	static final class DowngradeFilter extends TurboFilter {

		@Override
		public FilterReply decide(Marker marker, ch.qos.logback.classic.Logger logger, Level level, String format,
				Object[] params, Throwable t) {
			if (level != Level.ERROR || !HANDLER_LOGGER.equals(logger.getName()) || !isExpected(format)) {
				return FilterReply.NEUTRAL;
			}
			log.debug(format);
			return FilterReply.DENY;
		}

	}

}
