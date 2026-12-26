package com.jandilog.common.validation;

import java.util.Collection;
import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;

import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimplePerformantInstrumentation;
import graphql.execution.instrumentation.parameters.InstrumentationFieldFetchParameters;
import graphql.schema.DataFetcher;

// 인자에 DB가 받지 못하는 글자가 있으면 리졸버를 부르지 않고 INVALID_INPUT. 막지 않으면 DB 오류가 500과 긴 로그로 남는다 (S1-26-01).
// 먼저 등록한 계측이 안쪽에서 실행되므로 로그인 확인(RootFieldAccessGuard) 다음에 검사한다
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UnstorableInputInstrumentation extends SimplePerformantInstrumentation {

	@Override
	public DataFetcher<?> instrumentDataFetcher(DataFetcher<?> dataFetcher,
			InstrumentationFieldFetchParameters parameters, InstrumentationState state) {
		if (parameters.getExecutionStepInfo().getFieldDefinition().getArguments().isEmpty()) {
			return dataFetcher;
		}
		return environment -> {
			if (hasUnstorableChar(environment.getArguments())) {
				throw new ApiException(ErrorCode.INVALID_INPUT);
			}
			return dataFetcher.get(environment);
		};
	}

	// 입력 객체와 목록 안쪽까지 본다
	static boolean hasUnstorableChar(Object value) {
		return switch (value) {
			case String text -> InputRules.hasUnstorableChar(text);
			case Map<?, ?> fields -> hasUnstorableChar(fields.values());
			case Collection<?> items -> items.stream().anyMatch(UnstorableInputInstrumentation::hasUnstorableChar);
			case null, default -> false;
		};
	}

}
