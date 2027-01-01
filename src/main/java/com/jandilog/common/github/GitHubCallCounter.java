package com.jandilog.common.github;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestInitializer;
import org.springframework.stereotype.Component;

// 서버가 GitHub를 부른 횟수를 정시 단위로 메모리에 센다 (기능명세서 9장 GitHub 호출 기록).
// 실제 호출은 RestClient가 요청을 만들 때, 몫은 GrassAutoRefreshService가 잡고 돌려줄 때 센다.
// Redis에 옮겨 적는 일은 GitHubCallUsageService가 맡는다
@Component
public class GitHubCallCounter implements ClientHttpRequestInitializer {

	// BUDGET 시간당 상한에서 쓴 몫, GRAPHQL · REST 실제 호출
	public enum Kind {
		BUDGET, GRAPHQL, REST
	}

	public record Key(Instant hour, Kind kind) {
	}

	private final Clock clock;
	private final Map<Key, Long> counts = new HashMap<>();

	public GitHubCallCounter(Clock clock) {
		this.clock = clock;
	}

	// GraphQL은 모두 POST, REST는 모두 GET이다
	@Override
	public void initialize(ClientHttpRequest request) {
		add(clock.instant().truncatedTo(ChronoUnit.HOURS),
				HttpMethod.POST.equals(request.getMethod()) ? Kind.GRAPHQL : Kind.REST, 1);
	}

	public synchronized void add(Instant hour, Kind kind, long calls) {
		if (calls != 0) {
			counts.merge(new Key(hour, kind), calls, Long::sum);
		}
	}

	// 아직 옮겨 적지 않은 값을 꺼내고 비운다
	public synchronized Map<Key, Long> drain() {
		Map<Key, Long> drained = Map.copyOf(counts);
		counts.clear();
		return drained;
	}

}
