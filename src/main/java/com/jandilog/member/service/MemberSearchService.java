package com.jandilog.member.service;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.validation.InputRules;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.dto.GithubMemberResponse;
import com.jandilog.member.repository.MemberRepository;
import com.jandilog.team.dto.TeamPersonResponse;

// 헤더 회원 검색 (기능명세서 8장, 2026-12-14 사용자 결정). ACTIVE 회원만, 팀은 찾지 않는다
@Service
public class MemberSearchService {

	static final int MIN_LENGTH = 2;
	static final int MAX_LENGTH = 50;
	static final int DEFAULT_SIZE = 5;
	static final int MAX_SIZE = 10;
	static final int MAX_GITHUB_IDS = 6;

	private final MemberRepository memberRepository;

	public MemberSearchService(MemberRepository memberRepository) {
		this.memberRepository = memberRepository;
	}

	@Transactional(readOnly = true)
	public List<TeamPersonResponse> search(String rawQuery, Integer first) {
		String query = normalize(rawQuery);
		String escaped = InputRules.likeEscape(query);
		return memberRepository.search(MemberStatus.ACTIVE, query.toLowerCase(Locale.ROOT), escaped + "%",
				"%" + escaped + "%", PageRequest.of(0, size(first))).stream()
				.map(TeamPersonResponse::from)
				.toList();
	}

	// GitHub 숫자 id로 찾은 활성 회원 (기능명세서 8장 '레포 정보'의 기여자). 1~6개
	@Transactional(readOnly = true)
	public List<GithubMemberResponse> findByGithubIds(List<String> githubIds) {
		if (githubIds.isEmpty() || githubIds.size() > MAX_GITHUB_IDS) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		Set<Long> ids = githubIds.stream().map(MemberSearchService::githubId).collect(Collectors.toSet());
		return memberRepository.findByStatusAndGithubIdIn(MemberStatus.ACTIVE, ids).stream()
				.map(member -> new GithubMemberResponse(member.getGithubId(), member.getId()))
				.toList();
	}

	private static long githubId(String raw) {
		try {
			long id = Long.parseLong(raw);
			if (id > 0) {
				return id;
			}
		}
		catch (NumberFormatException e) {
			// 아래에서 같은 오류로 처리
		}
		throw new ApiException(ErrorCode.INVALID_INPUT);
	}

	// 앞뒤 빈 칸과 맨 앞 '@' 하나를 지운다. 2~50자가 아니면 잘못된 입력
	static String normalize(String rawQuery) {
		String query = InputRules.trimBlank(rawQuery);
		if (query.startsWith("@")) {
			query = InputRules.trimBlank(query.substring(1));
		}
		int length = query.codePointCount(0, query.length());
		if (length < MIN_LENGTH || length > MAX_LENGTH) {
			throw new ApiException(ErrorCode.INVALID_INPUT);
		}
		return query;
	}

	// 1~10으로 자른다. 없으면 5
	static int size(Integer first) {
		if (first == null) {
			return DEFAULT_SIZE;
		}
		return Math.max(1, Math.min(MAX_SIZE, first));
	}

}
