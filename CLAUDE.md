# 잔디로그 백엔드 (GLog-Backend)

백엔드 전용 프로젝트. 리포: https://github.com/solmin6320/GLog-Backend
스택: Java 21 · Gradle(wrapper) · Spring Boot 4.2(Spring Security 7, Jackson 3) · Spring for GraphQL · JWT · JPA · PostgreSQL(Flyway, 운영 AWS RDS) · MongoDB(Atlas) · Redis 호환 Valkey(AWS ElastiCache) · 웹소켓(STOMP) · S3. 배포 AWS EC2(Docker + Caddy, 서울 리전).

## 철칙

1. 모든 대화·질문·답변·주석·커밋 메시지는 **한국어**, 파일은 **UTF-8**.
2. 기획서(`docs/`, 백엔드·프론트 공용 원본 `D:/GLog-specs`에 연결)가 정본. 구현 전에 해당 장을 먼저 읽는다. 충돌 시 **기능명세서 우선**. `전체 문서.md`는 손으로 고치지 않고 원본을 고친 뒤 그 폴더에서 `python -X utf8 _build.py`로 다시 묶는다.
3. **기획서에 없는 기능은 개발하지 않는다.** 기능 추가·변경·삭제 금지. 명세에 없는 규칙이 필요해 보이면 구현하지 말고 사용자에게 묻는다.
4. **중요한 결정은 사용자에게 먼저 질문**한다. Q-01~Q-22는 모두 확정이다(화면설계서 5-4-10, Q-21은 결번). 새로 미결이 생기거나 기획서에 없는 규칙이 필요하면 임의로 정하지 않는다.
5. **기획서에 없는 의존성은 추가하지 않는다.** 기획서 기술 스택(10장·0장 공통 스킬) 범위의 라이브러리만 쓴다. **예외: 개발 편의 도구 Lombok, Spring Boot DevTools는 사용자가 허용.** 그 밖이 꼭 필요하면 추가하지 말고 사용자에게 먼저 묻는다.
6. `README.md`는 건드리지 않는다.
7. **Git: 에이전트는 커밋 + 푸시만.** PR은 총괄(메인 대화)이 열고 머지는 사용자가 한다. **main 직접 푸시 절대 금지.** 브랜치 `feature/담당-기능`(수정은 `fix/`, 테스트 `test/`, 인프라 `chore/`). **커밋은 비슷한 기능을 묶은 적당한 크기**(무관한 도메인을 섞지도, 너무 잘게 쪼개지도 않는다), 테스트도 같은 방식이며 기능 커밋과 테스트 커밋은 따로. 브랜치는 **main 머지가 확인된 뒤 로컬·원격 모두 삭제**(총괄이 처리, 에이전트는 삭제하지 않는다).
8. 코드 주석은 짧게, **무엇을 했는지**만. AI 말투(“~합니다”, “다음과 같이” 등) 금지.
9. main에 머지되면 CI 통과 뒤 **운영에 자동 배포**된다(`.github/workflows/cd.yml`). 에이전트는 운영 서버·운영 DB·AWS·실제 GitHub API에 접근하지 않는다.

## 에이전트 팀 (12명, 모델 Opus 5.6 · effort high)

| 역할 | 인원 | 정의 파일 |
|---|---|---|
| 보안 | 2 | `.claude/agents/sec-*.md` |
| 기능 개발 | 4 | `.claude/agents/dev-*.md` |
| 테스트(단위+통합) | 4 | `.claude/agents/test-*.md` |
| DevOps | 2 | `.claude/agents/ops-*.md` |

모델·effort를 바꾸려면 각 파일 frontmatter의 `model`, `effort`만 수정한다. 팀 회의는 사용자가 요청할 때 진행하며, 안건·결정·보류를 한국어로 짧게 정리한다.

## 스킬

- 공통: `jandilog-rules`(코딩·Git 규칙), `jandilog-spec-first`(명세 조회·질문 절차)
- 전문: `jandilog-graphql-api`, `jandilog-data-layer`, `jandilog-judgment-warning`, `jandilog-testing`, `jandilog-devops`

## 결정을 찾는 곳

규칙과 수치는 여기에 옮겨 적지 않는다. 두 곳에 적으면 한쪽이 낡는다. 옛 결정 표의 원문은 `docs/보관/CLAUDE_이력.md`에 있다.

| 알고 싶은 것 | 보는 곳 |
|---|---|
| Q-01~Q-22 결정 목록 | 화면설계서 5-4-10 |
| 로그인, JWT, 관리자 승격, PKCE | 기능명세서 1장 |
| 팀, 초대, 추방, 팀 삭제 제한, 시스템 관리자의 팀 권한 | 기능명세서 2장 |
| 글, 입력 상한, 글의 팀 연결 | 기능명세서 3장 |
| 판정, 잔디 조회와 캐시, 보류, 빠진 주 보충 | 기능명세서 5장, DB명세서 4-2 |
| 경고, 벌칙, 재계산, 팀 변동 | 기능명세서 6장, DB명세서 4-3 |
| 면제, 정정 | 기능명세서 7장 |
| 프로필, 활동 그래프, 레포 보기 | 기능명세서 8장 |
| 관리자 기능, 회원 정지, 관리자 행동 기록 | 기능명세서 9장 |
| 접근 제어, 쿼리 한도, 운영 프로필, 요청 방어 수치 | 기능명세서 10장 |
| 팀 채팅, GitHub 이슈 알림, 실시간 연결 상한 | 기능명세서 12장, DB명세서 4-7 |
| 빈 칸 규칙 등 입력 검증, 화면 문구 | 화면설계서 5-2-8, 5-4 |
| 테이블, Redis 키, 컬렉션, 마이그레이션 | DB명세서 1~3장, 부록 |

## 명세서에 없는 결정

코드나 설정을 고칠 때 알아야 하지만 명세서에는 없는 것만 적는다. 날짜는 2026년.

| 항목 | 결정 |
|---|---|
| 웹 직접 호출 | 웹 브라우저는 Vercel 리라이트 없이 백엔드를 직접 부른다. 프록시를 거치면 Caddy의 IP당 제한이 모든 사용자를 한 IP로 센다. CORS 허용 출처는 `WEB_BASE_URL` 하나, maxAge 1시간 (12-12 사용자 결정) |
| `AUTH_REQUIRE_CODE_VERIFIER` | 코드 기본값과 운영 모두 true다(운영은 12-25에 켜고 로그인을 확인했다). false로 되돌리지 않는다. 앱도 `code_challenge`와 `codeVerifier`를 보내야 로그인된다 (12-08) |
| 빈도 제한 수치 | IP당 수치의 정본은 `deploy/Caddyfile`. 로그인한 `/graphql` 600, 토큰 없는 `/graphql` 30, 로그인 시작·콜백 20, `/ws` 300, 웹훅 300(모두 1분) |
| 웹소켓 세부 상한 | 세션당 구독 60개, SUBSCRIBE 1분 200번(`ChatSessionRegistry`), 보내기 시한은 `ChatWebSocketConfig`. 연결 수 상한은 기능명세서 12장 (12-12) |
| 관리자의 팀 기능 사용 | 관리자 권한으로 팀 기능을 쓰면 서버 로그(INFO)에 남긴다. DB 기록 대상은 기능명세서 9장 (10-19) |
| 위험 수용 | 여러 IP를 쓰는 분산 공격, 복잡도 안의 무거운 조회(12-09). 팀장을 위임한 뒤 추방으로 자기 경고 카테고리가 빠지는 것은 설계상 허용(12-10). 앱 딥링크는 커스텀 스킴을 유지(12-09) |
| 만들지 않는 것 | 개인 면제 요청의 주차·건수 상한, OAuth scope 축소, 백업 보관 기간 설정, Mongo TLS 완화 옵션 검사, 회원 GitHub 토큰 보관, 관리자 강등 (10-07 회의, 10-29) |
| 기동 로그 | 기동이 끝나면 `ADMIN_GITHUB_IDS`의 id 개수(중복 제외)만 INFO 한 줄로 남긴다. id 값은 남기지 않고 0개여도 기동한다 (10-19) |
| 운영 접속 | `DB_SSL_MODE`는 `require` 이상, `REDIS_SSL=true`. 서버 포트는 `SERVER_PORT`, 없으면 `PORT`. EC2는 public subnet, NAT Gateway 없음. RDS·ElastiCache는 EC2 보안 그룹에서만 받는다 (10-31) |
| Spring Boot 4.2 | MongoDB 주소 키는 `spring.mongodb.uri`다. 옛 키 `spring.data.mongodb.uri`를 쓰면 오류 없이 localhost에 붙는다(`MongoUriConnectionIntegrationTest`가 막는다). JSON은 Jackson 3(`tools.jackson`)을 쓴다(애너테이션만 `com.fasterxml.jackson.annotation` 그대로). 4.2.0으로 내리지 않는다(공개 취약점) (12-25) |
| 메모리 | 앱 컨테이너 한도 1,200MB, 힙 768MB. 배포 직후 약 513MB(12-25). 1,100MB에 가까우면 힙과 한도를 조정한다 |
| 남겨 둔 옛 값 | 관리자 기록의 `REJECT_MEMBER`는 예전 행 때문에 남긴 값이다. 쓰는 코드가 없어도 지우지 않는다 (12-14) |
