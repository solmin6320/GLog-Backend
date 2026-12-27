package com.jandilog.common.ratelimit;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import com.jandilog.common.security.AuthenticatedMember;
import com.jandilog.common.validation.InputRules;

import graphql.execution.ExecutionStepInfo;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters;
import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLSchema;

// 쓰기 Mutation과 검색어가 있는 posts 루트 필드를 실행하기 전에 회원별 상한을 센다 (2026-12-12·12-26 사용자 결정).
// 별칭으로 묶은 필드도 하나씩 센다.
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
		WriteKind kind = kindOf(parameters.getExecutionContext().getGraphQLSchema(), step);
		if (kind == null) {
			return dataFetcher;
		}
		return environment -> {
			if (kind == WriteKind.POST_SEARCH && !hasSearchTerm(environment)) {
				return dataFetcher.get(environment);
			}
			Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
			if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedMember member) {
				limiter.check(member.id(), kind);
			}
			return dataFetcher.get(environment);
		};
	}

	// 제한 대상 루트 필드가 아니면 null
	private static WriteKind kindOf(GraphQLSchema schema, ExecutionStepInfo step) {
		String type = step.getObjectType().getName();
		String field = step.getFieldDefinition().getName();
		GraphQLObjectType mutationType = schema.getMutationType();
		if (mutationType != null && mutationType.getName().equals(type)) {
			return WriteKind.ofField(field);
		}
		boolean posts = schema.getQueryType().getName().equals(type) && WriteKind.POST_SEARCH.fieldName().equals(field);
		return posts ? WriteKind.POST_SEARCH : null;
	}

	// 빈 칸뿐인 q는 검색이 아니다
	private static boolean hasSearchTerm(DataFetchingEnvironment environment) {
		return !InputRules.trimBlank(environment.getArgument("q")).isEmpty();
	}

}
