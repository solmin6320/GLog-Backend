package com.jandilog.chat.github.service;

import java.util.Locale;
import java.util.regex.Pattern;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;

// 레포 이름 owner/name 검사 (DB명세서 1-20). GitHub 규칙: 소유자 영문·숫자·하이픈 39자, 레포 영문·숫자·.·_·- 100자
public final class RepoFullNames {

	static final int MAX_LENGTH = 140;

	private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9-]{1,39}/[A-Za-z0-9._-]{1,100}");

	private RepoFullNames() {
	}

	// 앞뒤 빈 칸을 빼고 형식을 검사한다. 틀리면 잘못된 입력
	public static String normalize(String raw) {
		String name = InputRules.trimBlank(raw);
		if (name.length() > MAX_LENGTH || !FORMAT.matcher(name).matches()) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		String repo = name.substring(name.indexOf('/') + 1);
		if (repo.equals(".") || repo.equals("..")) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return name;
	}

	// 비교는 소문자로
	public static String key(String name) {
		return name.toLowerCase(Locale.ROOT);
	}

}
