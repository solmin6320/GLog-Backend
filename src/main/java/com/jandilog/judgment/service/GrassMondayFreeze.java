package com.jandilog.judgment.service;

import static com.jandilog.common.time.TimeZones.KST;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

// 월요일 00:00부터 정기 판정 시각(weekly-cron, 기본 07:00)까지 잔디 자동 갱신·[새로고침]을 막는다 (2026-12-12 PM 결정).
// 이 구간에 월요일 캐시가 미리 생기면 06:00 갱신이 실패한 회원의 판정이 새벽 값을 쓰게 되기 때문이다
@Component
public class GrassMondayFreeze {

	// cron을 읽지 못하거나 월요일 안에 다음 실행이 없을 때 쓰는 끝 시각
	static final LocalTime DEFAULT_END = LocalTime.of(7, 0);

	private final Clock clock;
	private final LocalTime end;

	@Autowired
	public GrassMondayFreeze(Clock clock, @Value("${jandilog.judgment.weekly-cron:0 0 7 * * MON}") String weeklyCron) {
		this(clock, endOf(weeklyCron));
	}

	GrassMondayFreeze(Clock clock, LocalTime end) {
		this.clock = clock;
		this.end = end;
	}

	// 월요일 00:00 뒤 첫 실행 시각이 같은 월요일이면 그 시각, 아니면 07:00
	static LocalTime endOf(String weeklyCron) {
		if (weeklyCron == null || !CronExpression.isValidExpression(weeklyCron)) {
			return DEFAULT_END;
		}
		ZonedDateTime monday = ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, KST);
		ZonedDateTime next = CronExpression.parse(weeklyCron).next(monday.minusNanos(1));
		if (next == null || !next.toLocalDate().equals(monday.toLocalDate())) {
			return DEFAULT_END;
		}
		return next.toLocalTime();
	}

	// 막는 구간이면 끝날 때까지 남은 시간
	public Optional<Duration> remaining() {
		LocalDateTime now = LocalDateTime.now(clock.withZone(KST));
		if (now.getDayOfWeek() != DayOfWeek.MONDAY) {
			return Optional.empty();
		}
		LocalDateTime until = now.toLocalDate().atTime(end);
		return now.isBefore(until) ? Optional.of(Duration.between(now, until)) : Optional.empty();
	}

	public boolean active() {
		return remaining().isPresent();
	}

}
