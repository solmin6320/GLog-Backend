package com.jandilog.chat.github.service;

import java.util.Locale;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.jandilog.chat.domain.ChatBot;
import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.service.GithubEventParser.Accepted;
import com.jandilog.chat.github.service.GithubEventParser.Ping;
import com.jandilog.chat.github.service.GithubEventParser.Result;
import com.jandilog.chat.repository.TeamRepoLinkRepository;
import com.jandilog.chat.service.ChatMessageService;
import com.jandilog.common.ratelimit.WriteRateLimiter;
import com.jandilog.team.repository.TeamRepository;

// GitHub 웹훅 받기 (기능명세서 12장, DB명세서 1-20)
// 연결 없음·삭제된 팀 404, 서명 불일치 401, 본문 레포 이름 다름·잘못된 본문 400, ping 200, 다루지 않는 사건 204.
// 서명이 맞는 요청은 연결 하나당 1분 상한을 넘으면 본문 없이 429 (2026-12-13 사용자 결정, P-02)
@Service
public class GithubWebhookService {

	private static final Logger log = LoggerFactory.getLogger(GithubWebhookService.class);
	// GitHub 전달 id(GUID). Redis 키에 들어가므로 글자와 길이를 제한한다
	private static final Pattern DELIVERY_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
	// 연결 id는 0으로 시작하지 않는 숫자만. 02·+2·2/ 같은 다른 표기로 같은 연결에 닿지 않게 한다 (S2-C14·C-16)
	private static final Pattern LINK_ID = Pattern.compile("[1-9][0-9]{0,17}");

	private final TeamRepoLinkRepository linkRepository;
	private final TeamRepository teamRepository;
	private final ChatMessageService messageService;
	private final GithubDeliveryGuard deliveryGuard;
	private final WriteRateLimiter rateLimiter;
	private final ObjectMapper objectMapper;

	public GithubWebhookService(TeamRepoLinkRepository linkRepository, TeamRepository teamRepository,
			ChatMessageService messageService, GithubDeliveryGuard deliveryGuard, WriteRateLimiter rateLimiter,
			ObjectMapper objectMapper) {
		this.linkRepository = linkRepository;
		this.teamRepository = teamRepository;
		this.messageService = messageService;
		this.deliveryGuard = deliveryGuard;
		this.rateLimiter = rateLimiter;
		this.objectMapper = objectMapper;
	}

	public HttpStatus receive(String rawLinkId, String eventType, String signature, String deliveryId, byte[] body) {
		TeamRepoLink link = findLink(rawLinkId);
		if (link == null || !teamAlive(link.getTeamId())) {
			return HttpStatus.NOT_FOUND;
		}
		if (!GithubSignatureVerifier.verify(link.getWebhookSecret(), body, signature)) {
			return HttpStatus.UNAUTHORIZED;
		}
		// 서명이 맞는 요청만 센다
		if (!rateLimiter.tryAcceptWebhook(link.getId())) {
			return HttpStatus.TOO_MANY_REQUESTS;
		}
		JsonNode payload = parseJson(body);
		if (payload == null) {
			return HttpStatus.BAD_REQUEST;
		}
		if ("ping".equals(eventType)) {
			return HttpStatus.OK;
		}
		String repo = GithubEventParser.repoFullName(payload);
		if (repo == null || !RepoFullNames.key(repo).equals(RepoFullNames.key(link.getRepoFullName()))) {
			return HttpStatus.BAD_REQUEST;
		}
		Result result;
		try {
			result = GithubEventParser.parse(eventType, payload);
		} catch (IllegalArgumentException e) {
			return HttpStatus.BAD_REQUEST;
		}
		if (result instanceof Ping) {
			return HttpStatus.OK;
		}
		if (!(result instanceof Accepted accepted)) {
			return HttpStatus.NO_CONTENT;
		}
		if (deliveryId == null || !DELIVERY_ID.matcher(deliveryId).matches()) {
			return HttpStatus.BAD_REQUEST;
		}
		// 대소문자만 바꾼 같은 전달 id로 한 번 더 올리지 못하게 소문자로 맞춘다 (S2-C06)
		String delivery = deliveryId.toLowerCase(Locale.ROOT);
		if (!deliveryGuard.claim(delivery)) {
			// 이미 받은 전달: GitHub가 다시 보내지 않게 성공으로 답한다
			return HttpStatus.OK;
		}
		boolean bodyClaimed = false;
		try {
			bodyClaimed = deliveryGuard.claimBody(link.getId(), body);
			if (!bodyClaimed) {
				// 전달 id만 바꿔 다시 보낸 같은 본문 (A-05)
				return HttpStatus.OK;
			}
			post(link, accepted.event());
		} catch (RuntimeException e) {
			if (bodyClaimed) {
				deliveryGuard.releaseBody(link.getId(), body);
			}
			deliveryGuard.release(delivery);
			throw e;
		}
		return HttpStatus.OK;
	}

	private void post(TeamRepoLink link, GithubIssueEvent event) {
		ChatBot bot = new ChatBot(event.repo(), event.event(), (int) event.issueNumber(),
				event.issueTitle(), event.issueUrl(), event.actorLogin());
		messageService.postBotMessage(link.getChannelId(), bot, event.content());
		log.info("GitHub 이슈 봇 메시지를 올렸어요. (linkId={}, event={})", link.getId(), event.event());
	}

	private TeamRepoLink findLink(String rawLinkId) {
		if (rawLinkId == null || !LINK_ID.matcher(rawLinkId).matches()) {
			return null;
		}
		try {
			return linkRepository.findById(Long.parseLong(rawLinkId)).orElse(null);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private boolean teamAlive(long teamId) {
		return teamRepository.findById(teamId).filter(team -> !team.isDeleted()).isPresent();
	}

	private JsonNode parseJson(byte[] body) {
		try {
			JsonNode node = objectMapper.readTree(body);
			return node != null && node.isObject() ? node : null;
		} catch (JacksonException e) {
			return null;
		}
	}

}
