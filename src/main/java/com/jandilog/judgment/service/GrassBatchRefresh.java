package com.jandilog.judgment.service;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.slf4j.Logger;

import com.jandilog.judgment.repository.JudgmentSourceRepository.MemberRef;

// 회원 전원의 잔디를 차례로 다시 불러오고 성공·실패·실패 사유를 센다. 한 회원이 실패해도 나머지는 이어서 한다.
// label은 로그 머리말("잔디", "잔디 전체 이력", "GitHub 프로필"), log는 부른 쪽 로거
public final class GrassBatchRefresh {

	public record Result(int total, int refreshed, int failed, Map<String, Integer> failureReasons) {
	}

	private GrassBatchRefresh() {
	}

	public static Result run(List<MemberRef> members, Consumer<MemberRef> refresh, String label, Logger log) {
		int refreshed = 0;
		int failed = 0;
		GrassFailureTally tally = new GrassFailureTally();
		for (MemberRef member : members) {
			try {
				refresh.accept(member);
				refreshed++;
			}
			catch (GrassFetchException e) {
				failed++;
				tally.add(e);
				log.warn("{} 갱신 실패 memberId={} reason={}", label, member.id(), e.failureKey());
			}
			catch (RuntimeException e) {
				failed++;
				tally.addUnexpected(e);
				log.error("{} 갱신 중 예기치 못한 오류 memberId={}", label, member.id(), e);
			}
		}
		log.info("{} 갱신 완료 total={} refreshed={} failed={}", label, members.size(), refreshed, failed);
		if (!tally.isEmpty()) {
			log.warn("{} 갱신 실패 사유 분포 {}", label, tally);
		}
		return new Result(members.size(), refreshed, failed, tally.counts());
	}

}
