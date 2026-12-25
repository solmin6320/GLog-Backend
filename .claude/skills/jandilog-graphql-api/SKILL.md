---
name: jandilog-graphql-api
description: 잔디로그 GraphQL API·인증·권한 구현 규칙. 스키마(.graphqls), 리졸버, @BatchMapping, JWT/OAuth 로그인, 에러 응답을 만들 때 사용한다.
---

# GraphQL API · 인증 (기능명세서 1·10장, 화면설계서 5-2, 5-4)

## 구조
- API는 `/graphql` 하나. REST는 GitHub 웹훅(`/webhooks/github/{연결 id}`)뿐이고, 실시간 채팅은 STOMP `/ws`다. 채팅 이미지는 서버가 준 주소(presigned)로 S3에 바로 올린다. 프로필 사진 업로드는 없다(GitHub 사진만).
- 스키마 파일 `src/main/resources/graphql/*.graphqls`, 도메인별 분리. 스키마 변경은 사용자 승인을 받고, 머지되면 총괄이 프론트에 알린다.
- 리졸버 `@Controller` + `@QueryMapping`/`@MutationMapping`. 목록의 작성자·댓글 수 등은 **`@BatchMapping`** 으로 N+1 방지.
- 페이지네이션은 커서 기반 20개, `{items, nextCursor}` (Q-06 확정). 요청 하나에 Mutation 루트 필드는 하나만 받는다. 깊이 10, 복잡도 50.

## 인증·권한
- GitHub OAuth2 → 백엔드 콜백 한 곳 → **일회용 코드(Redis 60초)** 발급 → 토큰 교환. 토큰을 URL에 싣지 않는다. 웹은 웹 주소, 앱은 딥링크(기본값 `com.jandilog.app://auth`, 설정으로 변경 가능)로 복귀.
- 로그인 시작 때 받은 `code_challenge`(S256)가 있으면 `exchangeAuthCode`의 `codeVerifier`와 맞아야 한다(PKCE).
- 첫 로그인 회원은 승인 없이 바로 `ACTIVE`다. 상태는 `ACTIVE` / `SUSPENDED`(이용 정지, `me`만 가능, 나머지는 `ACCOUNT_SUSPENDED`). 역할 `MEMBER`/`ADMIN`.
- 루트 필드는 기본 거부다. 공개는 `exchangeAuthCode`, 로그인만 필요한 것은 `me`, 나머지는 활성 회원.
- 권한은 **`@PreAuthorize` 메서드 단위.** 팀장 전용(팀 관리·개인 면제 요청)은 팀 컨텍스트로 검사. 시스템 관리자(ACTIVE+ADMIN)는 team·팀원 목록·초대코드·보낸 초대·현황판 조회와 추방·초대·철회·공개 설정·위임·팀 삭제를 모든 팀에 쓴다(기능명세서 2장 '시스템 관리자의 팀 권한'). 팀 글 관리와 개인 면제 요청을 포함한 그 밖의 팀 기능은 관리자도 소속·팀장이어야 한다.
- CORS는 웹 도메인만. JWT 만료 → 인증 오류(E-03).

## 에러
- 예외는 전역 핸들러로 일관 변환. 500에 내부 정보 노출 금지(E-52). 403(E-09), 404(E-53).
- 사용자에게 보이는 문구는 화면설계서 5-4의 해요체 문구를 그대로 쓴다. 웹은 서버 문구가 아니라 `extensions.code`로 문구를 고르므로 **오류 코드 이름을 바꾸지 않는다.**

## 화면·기능 경계 (만들지 말 것)
팀·공지까지 찾는 전역 검색, 푸시·메일, 랭킹, 대댓글, 임시저장, 관리 로그 조회 API는 제외 범위(기능명세서 0장). 회원 검색과 사이트 안 알림은 있다.
게시판 검색은 제목·내용·태그만(2자 이상, 50자 이하: E-61, E-63).
