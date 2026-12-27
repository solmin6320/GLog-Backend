package com.jandilog.profile.dto;

import java.time.LocalDate;
import java.util.List;

import com.jandilog.common.time.KstFormats;
import com.jandilog.judgment.dto.GrassSnapshot;

// 프로필의 GitHub 잔디 (PR-01 ⑦). 캐시에 있는 구간 그대로이고 GitHub를 부르지 않는다. fetchedAt이 "오늘 오전 6시 기준"의 갱신 시각이다.
// joinedOn은 GitHub 가입일이고 전체 이력 캐시를 쓰지 못했으면 null이다
public record ProfileGrass(String from, String to, String joinedOn, String fetchedAt, List<Day> days) {

	public record Day(String date, int count) {
	}

	public static ProfileGrass from(GrassSnapshot snapshot, LocalDate joinedOn) {
		return new ProfileGrass(snapshot.from().toString(), snapshot.to().toString(),
				joinedOn == null ? null : joinedOn.toString(), KstFormats.of(snapshot.fetchedAt()),
				snapshot.days().stream().map(day -> new Day(day.date().toString(), day.count())).toList());
	}

}
