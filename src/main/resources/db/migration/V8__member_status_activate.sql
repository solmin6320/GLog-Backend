-- V8__member_status_activate.sql
-- 가입 승인제 폐지 1단계(2026-12-12 사용자 결정): 승인 대기·거절 회원을 정상 회원(ACTIVE)으로 바꾼다.
-- 역할은 그대로 둔다. 승인 시각이 없으면 마이그레이션 시각(KST, 초 단위)으로 채운다.
-- ck_member_status와 status 기본값 'PENDING'은 3단계에서 정리한다.
UPDATE member
SET status      = 'ACTIVE',
    approved_at = COALESCE(approved_at, date_trunc('second', now() AT TIME ZONE 'Asia/Seoul'))
WHERE status IN ('PENDING', 'REJECTED');
