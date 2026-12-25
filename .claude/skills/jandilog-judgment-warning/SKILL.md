---
name: jandilog-judgment-warning
description: 잔디로그 주간 판정·경고·면제·정정·재계산 구현 규칙 요약. judgment, warning, exemption, 벌칙, 스케줄러 코드를 만들거나 테스트할 때 사용한다.
---

# 판정·경고 (기능명세서 5~7장, DB 1-6~1-14, 4-2·4-3)

## 판정
- 개인 단위, 여러 팀이어도 1회. 기간 월 00:00~일 23:59 KST. 월요일 오전 자동(잔디 캐시 갱신 **이후**).
- 통과 = 인증일 ≥ 3 **AND** 기록글 ≥ 1. 인증일 = `has_grass OR has_record`인 날 수(같은 날 둘 다여도 1).
- 제외(`EXCLUDED`): NO_TEAM, FIRST_WEEK(`member.first_team_joined_at`, 생애 1회), SUSPENDED(그 주에 하루라도 이용 정지). 면제(`EXEMPT`): EXEMPTION_PERIOD, PERSONAL_EXEMPTION, LOOKUP_EXPIRED(조회 한도 62일을 넘김). 면제 기간과 개인 면제가 겹치면 독립 보존(E-44).
- 대상은 그 주(월 00:00~일 23:59:59)에 **하루라도** 팀에 속했던 회원이다(Q-04, 12-09 변경). 그 주에 속했던 팀 전부 → `judgment_team`. 일자별 근거 7행 → `judgment_day`.
- 판정은 **PostgreSQL + Redis 잔디 캐시만** 읽는다(Mongo 접근 금지). `post_index.is_record`, `written_date` 사용.
- GitHub 조회 실패 → 그 회원만 `HOLD`, 경고 없음. 사유 `API_ERROR`(재시도) / `IDENTITY_MISMATCH`(재로그인).
- 조회 한도(62일)를 넘은 보류: API_ERROR는 면제(LOOKUP_EXPIRED), IDENTITY_MISMATCH는 미달로 확정한다. 그 주에 등록된 면제가 있으면 그 면제가 앞선다(Q-15). 다시 로그인하면 한도 안의 IDENTITY_MISMATCH 보류를 다시 판정한다.
- 빠진 주 보충은 기능명세서 5장 '빠진 판정 보충'(Q-16, E-34).
- 재실행은 HOLD만. `(member_id, week_start)` UNIQUE 기반 멱등(E-35). 확정 상태는 skip.
- 확정 판정은 글 삭제로 불변. 바뀌는 길은 관리자 정정(PASS/FAIL/EXEMPT만, HOLD·EXCLUDED 정정 불가)뿐.

## 경고
- 미달 시 사람당 1개(`UNIQUE(member_id, week_start)`), 그 주에 속했던 팀 전부를 `warning_team`에.
- 2주 연속 통과 → 가장 오래된 **살아있는** 경고 1개 차감, 연속 0. 3회 도달 시 차감 중지.
- 벌칙 이행(`penalty_fulfillment`) → 경고 0. **되돌릴 수 없는 고정점.** 이전 주차 정정·복구는 기록만 고치고 카운트 미반영(E-58, E-59).
- 추방·팀삭제 → 그 팀 `warning_team.removed_at`, 0개 남으면 경고 소프트 삭제(`KICKED`/`TEAM_DELETED`). 자진 탈퇴는 유지. 팀 삭제는 삭제 시각보다 먼저 만든 경고에만, 추방은 늦게 만든 경고에도 반영한다(기능명세서 6장).
- 추방·팀 삭제로 삭제 표시된 미달 주는 연속 통과를 끊지 않는다(Q-17).
- 삭제된 팀 경고도 복구 가능("삭제된 팀" 표시, E-43).

## 재계산 (가장 틀리기 쉬움)
```
회원 단위 락 → 최근 fulfilled_at(기준선) → deleted_at IS NULL 경고만 week_start 오름차순
→ 기준선 이전 제외 → EXEMPT·EXCLUDED 주는 끊지도 늘리지도 않고 건너뜀 → 처음부터 다시 계산
```
- **증감(+1/-1) 금지.** 저장된 카운트를 더하고 빼지 않고 전부 덮어쓴다(`member_warning_state` 류 캐시 포함).
- 세는 단위는 "미달 주차"가 아니라 "살아 있는 경고 레코드"(E-60).
- 정정·소급 면제는 **미리보기(무변경) → 확인 → 반영**. 미리보기는 DB를 바꾸지 않는다.
- 되돌릴 수 없는 관리자 행동은 `admin_action_log`에 기록(조회 API 만들지 않음).

## 확정 (화면설계서 5-4-10)
- Q-02 추방 후 아이디 재초대로 복귀하면 그 팀 카테고리 복원 + 경고 삭제 표시 해제.
- Q-03 보류가 남아 있는 동안 그 회원의 경고 재계산을 보류(끊지도 건너뛰지도 않음).
- Q-07 재시도 10분 간격 3회. Q-08 PostgreSQL 회원 행 비관적 락. Q-09 GitHub "사용자 없음"이면 재시도 없이 IDENTITY_MISMATCH.
- Q-10 경고 0개여도 2주 연속이면 연속 0 / 벌칙 대상(3개)에서는 연속 안 쌓음 / 3개 초과 허용 / 이행 시 연속 0.
- Q-11 기록글 날짜는 최초 저장일 고정, 판정 전 삭제 글 제외.
- Q-13 벌칙 이행 이전에 받은 경고는 이력에 상태 "이행 완료"로 표시하고 현재 경고 수·프로필 팀별 경고에는 넣지 않는다.

## 미결 (임의 결정 금지, 질문)
없음(Q-01~Q-22 모두 확정). 새로 생기면 총괄이 화면설계서 5-4-10에 Q 번호로 적는다.
