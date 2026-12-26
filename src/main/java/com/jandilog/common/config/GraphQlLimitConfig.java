package com.jandilog.common.config;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.jandilog.common.exception.ErrorCode;

import graphql.ExecutionResult;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.analysis.FieldComplexityEnvironment;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.analysis.MaxQueryDepthInstrumentation;
import graphql.execution.AbortExecutionException;
import graphql.execution.ExecutionContext;
import graphql.execution.FieldCollector;
import graphql.execution.FieldCollectorParameters;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationExecuteOperationParameters;
import graphql.language.OperationDefinition;

// 깊이·복잡도 한도. 초과하면 리졸버를 실행하지 않고 내부 수치 없이 해요체 오류만 내린다.
// 복잡도는 필드 하나당 1이라 별칭으로 같은 필드를 반복해도 그만큼 쌓인다. 응답이 크거나 글을 많이 읽는 Query 루트 필드만 10이다.
// Mutation은 요청 하나에 루트 필드 하나만 받는다 (2026-12-12 사용자 결정, A-01)
@Configuration
public class GraphQlLimitConfig {

	static final int MAX_DEPTH = 10;
	static final int MAX_COMPLEXITY = 50;
	static final int HEAVY_FIELD_COMPLEXITY = 10;
	// 10으로 세는 Query 루트 필드 (posts·popularTags는 2026-12-26 사용자 결정)
	private static final Set<String> HEAVY_QUERY_FIELDS = Set.of("repositoryView", "posts", "popularTags");

	@Bean
	MaxQueryDepthInstrumentation maxQueryDepthInstrumentation() {
		return new MaxQueryDepthInstrumentation(MAX_DEPTH) {
			@Override
			protected AbortExecutionException mkAbortException(int depth, int maxDepth) {
				return limitExceeded();
			}
		};
	}

	@Bean
	MaxQueryComplexityInstrumentation maxQueryComplexityInstrumentation() {
		return new MaxQueryComplexityInstrumentation(MAX_COMPLEXITY, GraphQlLimitConfig::complexity) {
			@Override
			protected AbortExecutionException mkAbortException(int totalComplexity, int maxComplexity) {
				return limitExceeded();
			}
		};
	}

	private static int complexity(FieldComplexityEnvironment environment, int childComplexity) {
		boolean heavy = "Query".equals(environment.getParentType().getName())
				&& HEAVY_QUERY_FIELDS.contains(environment.getFieldDefinition().getName());
		return (heavy ? HEAVY_FIELD_COMPLEXITY : 1) + childComplexity;
	}

	// 별칭·조각으로 루트 필드를 둘 이상 묶은 Mutation은 하나도 실행하지 않고 INVALID_INPUT. Query는 그대로 묶을 수 있다
	@Bean
	SimplePerformantInstrumentation singleRootMutationInstrumentation() {
		return new SimplePerformantInstrumentation() {
			@Override
			public InstrumentationContext<ExecutionResult> beginExecuteOperation(
					InstrumentationExecuteOperationParameters parameters, InstrumentationState state) {
				ExecutionContext context = parameters.getExecutionContext();
				if (context.getOperationDefinition().getOperation() == OperationDefinition.Operation.MUTATION
						&& rootFieldCount(context) > 1) {
					throw abort(ErrorCode.INVALID_INPUT);
				}
				return super.beginExecuteOperation(parameters, state);
			}
		};
	}

	// 실행될 루트 필드 수. 결과 키(별칭) 단위이고 @skip·@include와 조각을 반영한다
	static int rootFieldCount(ExecutionContext context) {
		FieldCollectorParameters parameters = FieldCollectorParameters.newParameters()
				.schema(context.getGraphQLSchema())
				.objectType(context.getGraphQLSchema().getMutationType())
				.fragments(context.getFragmentsByName())
				.variables(context.getCoercedVariables().toMap())
				.graphQLContext(context.getGraphQLContext())
				.build();
		return new FieldCollector().collectFields(parameters, context.getOperationDefinition().getSelectionSet())
				.size();
	}

	private static AbortExecutionException limitExceeded() {
		return abort(ErrorCode.QUERY_TOO_COMPLEX);
	}

	private static AbortExecutionException abort(ErrorCode code) {
		GraphQLError error = GraphqlErrorBuilder.newError()
				.errorType(code.graphQlType())
				.message(code.message())
				.extensions(Map.of("code", code.name()))
				.build();
		return new AbortExecutionException(List.of(error));
	}

}
