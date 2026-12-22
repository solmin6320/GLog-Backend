package com.jandilog.profile.dto;

import java.util.function.BooleanSupplier;

// 프로필 응답 하나에서 본인 잔디 자동 갱신을 한 번만 정한다 (2026-12-22 사용자 결정).
// grass · grassStatus · grassRefreshing이 따로 계산되므로, 먼저 읽은 필드가 옛 값이면 그 사이 갱신이 끝나도 갱신 중으로 남긴다
public final class GrassRefreshDecision {

	private Boolean refreshing;

	public synchronized boolean decideOnce(BooleanSupplier offer) {
		if (refreshing == null) {
			refreshing = offer.getAsBoolean();
		}
		return refreshing;
	}

}
