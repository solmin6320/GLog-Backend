package com.jandilog.judgment.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.jandilog.judgment.domain.JudgmentWeek;
import com.jandilog.member.domain.Member;
import com.jandilog.member.domain.MemberStatus;
import com.jandilog.member.repository.MemberRepository;

// 본인 화면(본인 프로필 잔디, 본인 주간 활동 이번 주)을 볼 때 잔디 캐시가 없으면 그 회원 것만 한 번 채운다
// (2026-12-05 PM 결정 D-a·D-b·D-e). 판정용 2주 캐시만 채우고 전체 이력은 부르지 않는다.
// DB 트랜잭션 밖에서 불러야 한다: GitHub를 기다리는 동안 커넥션을 쥐지 않게 리졸버가 조회보다 먼저 부른다
@Service
public class GrassViewFillService {

	private static final Logger log = LoggerFactory.getLogger(GrassViewFillService.class);
	private static final ZoneId KST = ZoneId.of("Asia/Seoul");

	private final MemberRepository memberRepository;
	private final GrassCacheService grassCacheService;
	private final Clock clock;

	public GrassViewFillService(MemberRepository memberRepository, GrassCacheService grassCacheService, Clock clock) {
		this.memberRepository = memberRepository;
		this.grassCacheService = grassCacheService;
		this.clock = clock;
	}

	// 채웠으면 true. 어떤 실패도 화면으로 올리지 않는다
	public boolean fillOwn(long memberId) {
		try {
			Member member = memberRepository.findById(memberId)
					.filter(found -> found.getStatus() == MemberStatus.ACTIVE)
					.orElse(null);
			if (member == null) {
				return false;
			}
			return grassCacheService.fillForView(memberId, member.getGithubId(), member.getGithubLogin());
		}
		catch (RuntimeException e) {
			log.warn("화면 잔디 채움을 건너뛰었어요 memberId={} type={}", memberId, e.getClass().getSimpleName());
			return false;
		}
	}

	// 주간 활동은 이번 주를 볼 때만 채운다. 조회 구간은 weekStart와 상관없이 지난 주 월요일~오늘 고정이다
	public boolean fillOwnWeek(long memberId, String weekStartText) {
		return isThisWeek(weekStartText) && fillOwn(memberId);
	}

	private boolean isThisWeek(String text) {
		if (text == null || text.isBlank()) {
			return true;
		}
		try {
			return LocalDate.parse(text.strip()).equals(JudgmentWeek.mondayOf(LocalDate.now(clock.withZone(KST))));
		}
		catch (DateTimeParseException e) {
			// 형식 오류는 조회가 INVALID_INPUT으로 답한다
			return false;
		}
	}

}
