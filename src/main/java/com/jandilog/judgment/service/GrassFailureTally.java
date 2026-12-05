package com.jandilog.judgment.service;

import java.util.Map;
import java.util.TreeMap;

// 일괄 갱신의 실패 사유 분포. 사유·HTTP 상태 숫자·예외 클래스 이름만 센다(토큰·응답 본문·GitHub 아이디는 남기지 않는다)
final class GrassFailureTally {

	private final Map<String, Integer> counts = new TreeMap<>();

	void add(GrassFetchException e) {
		counts.merge(e.failureKey(), 1, Integer::sum);
	}

	void addUnexpected(RuntimeException e) {
		counts.merge("UNEXPECTED/" + e.getClass().getSimpleName(), 1, Integer::sum);
	}

	boolean isEmpty() {
		return counts.isEmpty();
	}

	Map<String, Integer> counts() {
		return Map.copyOf(counts);
	}

	@Override
	public String toString() {
		return counts.toString();
	}

}
