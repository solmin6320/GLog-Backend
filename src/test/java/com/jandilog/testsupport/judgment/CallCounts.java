package com.jandilog.testsupport.judgment;

import java.util.Map;

import com.jandilog.common.github.GitHubCallCounter;
import com.jandilog.common.github.GitHubCallCounter.Kind;

// GitHubCallCounter에 센 실제 호출 수를 꺼내 "GRAPHQL n REST n"으로 만든다
public final class CallCounts {

	private CallCounts() {
	}

	public static String of(GitHubCallCounter counter) {
		var counts = counter.drain();
		return "GRAPHQL " + sum(counts, Kind.GRAPHQL) + " REST " + sum(counts, Kind.REST);
	}

	private static long sum(Map<GitHubCallCounter.Key, Long> counts, Kind kind) {
		return counts.entrySet().stream().filter(entry -> entry.getKey().kind() == kind)
				.mapToLong(Map.Entry::getValue).sum();
	}

}
