package com.jandilog.judgment.service;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

// 기동이 끝나면 잔디 기동 보충을 별도 스레드 하나에서 돌린다. 기동·정기 작업 스레드를 막지 않는다.
// 데몬 스레드라 JVM 종료를 막지 않고, 빈이 닫힐 때 중단 신호를 보내 회원 사이에서 멈춘다.
// 통합 테스트와 스케줄러를 끈 환경에서는 등록하지 않는다(JudgmentCatchUpListener와 같은 조건)
@Component
@Profile("!test")
@ConditionalOnProperty(name = "jandilog.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class GrassStartupRefillListener {

	private static final Logger log = LoggerFactory.getLogger(GrassStartupRefillListener.class);

	private final GrassStartupRefillService refillService;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "grass-startup-refill");
		thread.setDaemon(true);
		return thread;
	});
	private volatile boolean stopping;

	public GrassStartupRefillListener(GrassStartupRefillService refillService) {
		this.refillService = refillService;
	}

	@EventListener(ApplicationReadyEvent.class)
	public void onApplicationReady() {
		executor.execute(() -> {
			try {
				refillService.refillMissing(() -> stopping || Thread.currentThread().isInterrupted());
			}
			catch (RuntimeException e) {
				// 보충을 못 해도 06:00 갱신이 이어서 채운다
				log.error("기동 잔디 보충이 실패했어요", e);
			}
		});
	}

	@PreDestroy
	public void stop() {
		stopping = true;
		executor.shutdownNow();
	}

}
