package com.jandilog.common.github;

import java.time.Instant;

// 정시부터 한 시간 동안의 GitHub 호출 수. budgetCalls는 시간당 상한에서 쓴 몫, 나머지는 실제 호출이다
public record GitHubCallUsage(Instant hour, int budgetCalls, int graphqlCalls, int restCalls) {
}
