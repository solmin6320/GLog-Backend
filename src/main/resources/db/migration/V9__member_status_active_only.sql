-- V9__member_status_active_only.sql
-- 가입 승인제 폐지 3단계(2026-12-12 사용자 결정): member.status에서 승인 대기·거절 값을 없앤다.
-- V8 뒤에 남은 승인 대기·거절 행이 있으면 먼저 ACTIVE로 바꾼다(V8과 같은 규칙, 다시 돌려도 결과가 같다).
UPDATE member
SET status      = 'ACTIVE',
    approved_at = COALESCE(approved_at, date_trunc('second', now() AT TIME ZONE 'Asia/Seoul'))
WHERE status <> 'ACTIVE';

ALTER TABLE member ALTER COLUMN status SET DEFAULT 'ACTIVE';
ALTER TABLE member DROP CONSTRAINT IF EXISTS ck_member_status;
ALTER TABLE member ADD CONSTRAINT ck_member_status CHECK (status IN ('ACTIVE'));
