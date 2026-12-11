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

// StompSubProtocolHandler가 닫힌 세션(Unknown session)·거부한 프레임·STOMP 파싱 실패마다 남기는 ERROR 로그를 DEBUG로 낮춘다 (C-11).
// 파싱 실패 문구에는 클라이언트가 보낸 앞 글자가 들어가 줄바꿈·제어 문자를 공백으로 바꿔 남긴다
@Component
class ChatStompLogLevel {

	private static final Logger log = LoggerFactory.getLogger(ChatStompLogLevel.class);

	static final String HANDLER_LOGGER = StompSubProtocolHandler.class.getName();
	static final String SEND_FAILED_PREFIX = "Failed to send message to MessageChannel in session ";
	static final String PARSE_FAILED_PREFIX = "Failed to parse ";

	@PostConstruct
	void install() {
		if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context
				&& context.getTurboFilterList().stream().noneMatch(DowngradeFilter.class::isInstance)) {
			context.addTurboFilter(new DowngradeFilter());
		}
	}

	// 예상된 실패인가: 이미 정리된 세션의 프레임, 인터셉터가 거부한 프레임, 클라이언트가 보낸 깨진 프레임
	static boolean isExpected(String message) {
		if (message == null) {
			return false;
		}
		if (message.startsWith(PARSE_FAILED_PREFIX)) {
			return true;
		}
		if (!message.startsWith(SEND_FAILED_PREFIX)) {
			return false;
		}
		return message.contains(":Unknown session: ") || message.endsWith(":" + ChatStompInterceptor.DENIED_MESSAGE);
	}

	static String oneLine(String message) {
		return message.replaceAll("[\\p{Cc}\\u2028\\u2029]", " ");
	}

	static final class DowngradeFilter extends TurboFilter {

		@Override
		public FilterReply decide(Marker marker, ch.qos.logback.classic.Logger logger, Level level, String format,
				Object[] params, Throwable t) {
			if (level != Level.ERROR || !HANDLER_LOGGER.equals(logger.getName()) || !isExpected(format)) {
				return FilterReply.NEUTRAL;
			}
			if (log.isDebugEnabled()) {
				log.debug(oneLine(format));
			}
			return FilterReply.DENY;
		}

	}

}
