package com.jandilog.chat.github.service;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jandilog.chat.domain.ChatChannel;
import com.jandilog.chat.domain.RepoNewsKind;
import com.jandilog.chat.domain.TeamRepoLink;
import com.jandilog.chat.github.config.GithubWebhookProperties;
import com.jandilog.chat.github.dto.TeamRepoLinkResponse;
import com.jandilog.chat.github.dto.TeamRepoLinkResponse.TeamRepoLinkChannel;
import com.jandilog.chat.repository.ChatChannelRepository;
import com.jandilog.chat.repository.TeamRepoLinkRepository;
import com.jandilog.chat.service.ChatAccessService;
import com.jandilog.common.exception.ApiException;
import com.jandilog.common.exception.ErrorCode;
import com.jandilog.common.time.KstFormats;
import com.jandilog.team.repository.TeamRepository;

// GitHub 레포 연결·채널 변경·해제 (기능명세서 12장, DB명세서 1-20). 지금 그 팀의 팀장만
@Service
public class TeamRepoLinkService {

	static final int SECRET_BYTES = 32;
	// 팀당 레포 연결 상한 (2026-12-13 사용자 결정, P-07)
	public static final int LINK_LIMIT = 20;

	private final TeamRepoLinkRepository linkRepository;
	private final ChatChannelRepository channelRepository;
	private final TeamRepository teamRepository;
	private final ChatAccessService access;
	private final GithubWebhookProperties properties;
	private final Clock clock;
	private final SecureRandom random = new SecureRandom();

	public TeamRepoLinkService(TeamRepoLinkRepository linkRepository, ChatChannelRepository channelRepository,
			TeamRepository teamRepository, ChatAccessService access, GithubWebhookProperties properties,
			Clock clock) {
		this.linkRepository = linkRepository;
		this.channelRepository = channelRepository;
		this.teamRepository = teamRepository;
		this.access = access;
		this.properties = properties;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public List<TeamRepoLinkResponse> list(long memberId, long teamId) {
		access.requireLeader(teamId, memberId);
		List<TeamRepoLink> links = linkRepository.findByTeamIdOrderByIdAsc(teamId);
		Map<Long, ChatChannel> channels = channelRepository
				.findAllById(links.stream().map(TeamRepoLink::getChannelId).distinct().toList()).stream()
				.collect(Collectors.toMap(ChatChannel::getId, Function.identity()));
		return links.stream().map(link -> toResponse(link, channels.get(link.getChannelId()))).toList();
	}

	// 같은 레포(대소문자 무시)를 이미 연결했으면 CONFLICT, 팀당 20개를 넘으면 TEAM_REPO_LIMIT_EXCEEDED.
	// 팀 행을 잠가 동시 연결을 한 번만 받는다
	@Transactional
	public TeamRepoLinkResponse link(long memberId, long teamId, String rawRepoFullName, long channelId) {
		String repoFullName = RepoFullNames.normalize(rawRepoFullName);
		teamRepository.findByIdForUpdate(teamId);
		access.requireLeader(teamId, memberId);
		ChatChannel channel = requireTeamChannel(teamId, channelId);
		if (linkRepository.countByTeamId(teamId) >= LINK_LIMIT) {
			throw new ApiException(ErrorCode.TEAM_REPO_LIMIT_EXCEEDED);
		}
		if (linkRepository.existsByTeamIdAndRepoKey(teamId, RepoFullNames.key(repoFullName))) {
			throw new ApiException(ErrorCode.CONFLICT);
		}
		TeamRepoLink saved = linkRepository.saveAndFlush(
				TeamRepoLink.create(teamId, channel.getId(), repoFullName, newSecret(), memberId, now()));
		return toResponse(saved, channel);
	}

	@Transactional
	public TeamRepoLinkResponse changeChannel(long memberId, long linkId, long channelId) {
		TeamRepoLink link = lockAsLeader(memberId, linkId);
		ChatChannel channel = requireTeamChannel(link.getTeamId(), channelId);
		link.changeChannel(channel.getId());
		linkRepository.flush();
		return toResponse(link, channel);
	}

	// 채팅방에 올릴 소식 종류를 바꾼다. 비우면 아무것도 올리지 않는다
	@Transactional
	public TeamRepoLinkResponse changeNews(long memberId, long linkId, List<RepoNewsKind> kinds) {
		TeamRepoLink link = lockAsLeader(memberId, linkId);
		link.changeNews(kinds);
		linkRepository.flush();
		return toResponse(link, channelRepository.findById(link.getChannelId()).orElse(null));
	}

	// 웹훅 비밀값을 새로 만든다. 옛 값은 바로 무효 (2026-12-10 사용자 결정, S2-C04).
	// 동시 재발급을 차례로 처리해 나중에 끝난 응답의 값이 저장된 값이다 (C-17, S2-C20)
	@Transactional
	public TeamRepoLinkResponse regenerateSecret(long memberId, long linkId) {
		TeamRepoLink link = lockAsLeader(memberId, linkId);
		link.regenerateSecret(newSecret());
		linkRepository.flush();
		return toResponse(link, channelRepository.findById(link.getChannelId()).orElse(null));
	}

	@Transactional
	public void unlink(long memberId, long linkId) {
		TeamRepoLink link = linkRepository.findById(linkId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		access.requireLeader(link.getTeamId(), memberId);
		linkRepository.delete(link);
	}

	// 팀장인지 먼저 확인한 뒤 연결 행을 잠근다. 동시에 바꾼 다른 칸을 옛 값으로 덮지 않는다
	private TeamRepoLink lockAsLeader(long memberId, long linkId) {
		long teamId = linkRepository.findTeamIdById(linkId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		access.requireLeader(teamId, memberId);
		return linkRepository.findByIdForUpdate(linkId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	// 같은 팀의 채널이 아니면 없는 채널과 같게 본다
	private ChatChannel requireTeamChannel(long teamId, long channelId) {
		return channelRepository.findById(channelId).filter(channel -> channel.getTeamId() == teamId)
				.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	// SecureRandom 32바이트 16진수 64자
	private String newSecret() {
		byte[] bytes = new byte[SECRET_BYTES];
		random.nextBytes(bytes);
		return HexFormat.of().formatHex(bytes);
	}

	private TeamRepoLinkResponse toResponse(TeamRepoLink link, ChatChannel channel) {
		TeamRepoLinkChannel channelView = channel == null ? null
				: new TeamRepoLinkChannel(channel.getId().toString(), channel.getName());
		return new TeamRepoLinkResponse(link.getId().toString(), link.getRepoFullName(), channelView,
				properties.webhookUrl(link.getId()), link.getWebhookSecret(), KstFormats.of(link.getCreatedAt()),
				link.newsKinds(), KstFormats.of(link.getPullRequestSeenAt()));
	}

	private LocalDateTime now() {
		return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
	}

}
