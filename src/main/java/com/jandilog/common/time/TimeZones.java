package com.jandilog.common.time;

import java.time.ZoneId;

// 서비스 기준 시간대 (DB명세서 1-0)
public final class TimeZones {

	public static final ZoneId KST = ZoneId.of("Asia/Seoul");

	private TimeZones() {
	}

}
