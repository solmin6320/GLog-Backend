package com.jandilog.chat.service;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// 본문에서 멘션을 찾는다: @GitHub아이디(대소문자 무시), @전체, @all (기능명세서 12장 구현 결정 '멘션').
// 이메일처럼 앞에 영문·숫자가 붙은 @는 멘션으로 보지 않는다
public record ChatMentions(Set<String> logins, boolean all) {

	// GitHub 아이디: 영문·숫자·하이픈 39자 이내, 하이픈으로 시작하지 않는다
	private static final Pattern LOGIN = Pattern.compile("(?<![A-Za-z0-9_.-])@([A-Za-z0-9][A-Za-z0-9-]{0,38})(?![A-Za-z0-9-])");
	private static final Pattern ALL_KO = Pattern.compile("(?<![A-Za-z0-9_.-])@전체");

	public static ChatMentions parse(String content) {
		Set<String> logins = new LinkedHashSet<>();
		boolean all = ALL_KO.matcher(content).find();
		Matcher matcher = LOGIN.matcher(content);
		while (matcher.find()) {
			String login = matcher.group(1).toLowerCase(Locale.ROOT);
			if ("all".equals(login)) {
				all = true;
			} else {
				logins.add(login);
			}
		}
		return new ChatMentions(Set.copyOf(logins), all);
	}

}
