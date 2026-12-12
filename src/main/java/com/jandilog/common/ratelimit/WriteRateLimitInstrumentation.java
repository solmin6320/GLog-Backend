package com.jandilog.common.ratelimit;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.jandilog.common.security.AuthenticatedMember;

import graphql.execution.ExecutionStepInfo;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters;
import graphql.schema.DataFetcher;
import graphql.schema.GraphQLObjectType;

// 쓰기 Mutation 루트 필드를 실행하기 전에 회원별 1분 상한을 센다 (2026-12-12 사용자 결정).
// 로그인 회원이 아니면 세지 않고 넘긴다(RootFieldAccessGuard가 막는다)
@Component
public class WriteRateLimitInstrumentation extends SimplePerformantInstrumentation {

	private final WriteRateLimiter limiter;

	public WriteRateLimitInstrumentation(WriteRateLimiter limiter) {
		this.limiter = limiter;
	}

	@Override
	public DataFetcher<?> instrumentDataFetcher(DataFetcher<?> dataFetcher,
			InstrumentationFieldFetchParameters parameters, InstrumentationState state) {
		ExecutionStepInfo step = parameters.getExecutionStepInfo();
		if (step.getPath().getLevel() != 1) {
			return dataFetcher;
		}
		GraphQLObjectType mutationType = parameters.getExecutionContext().getGraphQLSchema().getMutationType();
		if (mutationType == null || !mutationType.getName().equals(step.getObjectType().getName())) {
			return dataFetcher;
		}
		WriteKind kind = WriteKind.ofField(step.getFieldDefinition().getName());
		if (kind == null) {
			return dataFetcher;
		}
		return environment -> {
			Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
			if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedMember member) {
				limiter.check(member.id(), kind);
			}
			return dataFetcher.get(environment);
		};
	}

}
