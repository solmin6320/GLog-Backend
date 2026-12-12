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

// 월요일 00:00부터 정기 판정 시각(weekly-cron, 기본 07:00) + 40분(보류 재시도 10분×3 뒤, 기본 07:40)까지
// 잔디 자동 갱신·[새로고침]을 막는다 (2026-12-12 PM 결정, 끝 시각 연장은 보안 검토 L2).
// 이 구간에 월요일 캐시가 미리 생기면 06:00 갱신이 실패한 회원의 판정이 새벽 값을 쓰게 되고,
// 판정·보류 재시도와 같은 시간에 GitHub 호출이 몰리기 때문이다
@Component
public class GrassMondayFreeze {

	// cron을 읽지 못하거나 월요일 안에 다음 실행이 없을 때 쓰는 판정 시각
	static final LocalTime DEFAULT_JUDGMENT = LocalTime.of(7, 0);
	// 판정 뒤 보류 재시도 세 번(10분 간격)이 끝날 때까지
	static final Duration AFTER_JUDGMENT = Duration.ofMinutes(40);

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

	// 판정 시각 + 40분. 자정을 넘기면 월요일 끝까지
	static LocalTime endOf(String weeklyCron) {
		LocalTime judgment = judgmentTimeOf(weeklyCron);
		LocalTime end = judgment.plus(AFTER_JUDGMENT);
		return end.isBefore(judgment) ? LocalTime.MAX : end;
	}

	// 월요일 00:00 뒤 첫 실행 시각이 같은 월요일이면 그 시각, 아니면 07:00
	static LocalTime judgmentTimeOf(String weeklyCron) {
		if (weeklyCron == null || !CronExpression.isValidExpression(weeklyCron)) {
			return DEFAULT_JUDGMENT;
		}
		ZonedDateTime monday = ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, KST);
		ZonedDateTime next = CronExpression.parse(weeklyCron).next(monday.minusNanos(1));
		if (next == null || !next.toLocalDate().equals(monday.toLocalDate())) {
			return DEFAULT_JUDGMENT;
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
