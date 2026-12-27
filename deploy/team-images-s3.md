# 팀 이미지(S3) 켜기

기능명세서 2장 '팀 이미지'(2026-12-27 사용자 결정). 채팅 첨부와 같은 버킷(`CHAT_S3_BUCKET`)의 `team/` 아래에 둔다. 채팅 첨부를 이미 켰다면 할 일은 **1장 권한 추가 하나**다. 버킷이 없으면 [chat-attachments-s3.md](chat-attachments-s3.md)를 먼저 한다.

`CHAT_S3_BUCKET`이 비어 있으면 팀 이미지 올리기만 꺼진다(`TEAM_IMAGE_UNAVAILABLE`). 팀 기능은 그대로다.

## 1. 인스턴스 역할 권한 (배포 전에)

EC2 인스턴스 역할의 S3 정책 `Statement`에 아래 하나를 더한다(`BUCKET`을 버킷 이름으로 바꾼다). 기존 `chat/*` 문장은 그대로 둔다.

```json
{
  "Sid": "TeamImageObjects",
  "Effect": "Allow",
  "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
  "Resource": "arn:aws:s3:::BUCKET/team/*"
}
```

- `PutObject`: 업로드 주소 서명과, 서버가 다시 만든 이미지 저장
- `GetObject`: 올린 파일 확인과 이미지 읽기
- `DeleteObject`: 바꾸기 · 지우기 · 팀 삭제와 매일 정리(04:40)
- `ListBucket`은 더하지 않는다. 서버는 DB에 기록한 키만 지우고 `team/` 아래를 나열하지 않는다. 그래서 없는 파일을 확인하면 404 대신 403이 오고, 서버는 "올리지 않은 파일"로 보고 경고 로그를 남긴다.
- 버킷은 비공개 그대로 둔다. 이미지는 `https://<DOMAIN>/team-images/<무작위 값>`으로 서버가 내려준다.

권한을 넣지 않고 배포하면 업로드 주소는 나오지만 PUT이 403으로 실패한다. 다른 기능에는 영향이 없다.

## 2. CORS · 서버 설정

- CORS는 채팅 첨부 설정(PUT, `content-type` · `if-none-match`)을 그대로 쓴다.
- 새로 넣을 환경변수는 없다. 이미지 주소의 앞부분은 `BACKEND_BASE_URL`이다.
- 상한을 바꿀 때만: `WRITE_LIMIT_TEAM_IMAGE_UPLOAD`(1분, 기본 10), `WRITE_LIMIT_DAILY_TEAM_IMAGE_UPLOAD`(하루, 기본 30)

## 3. 저장하는 키

| 키 | 내용 | 지우는 때 |
|---|---|---|
| `team/{teamId}/upload/{uploadId}` | 브라우저가 올린 원본 | 확정 직후. 확정하지 않으면 24시간 뒤 정리 |
| `team/{teamId}/image/{uploadId}` | 서버가 긴 변 256 이하로 줄이고 부가 정보 없이 다시 저장한 이미지(300KB 이하) | 바꾸기 · 지우기 · 팀 삭제 직후. 실패하면 24시간 뒤 정리 |

## 4. 켠 뒤 확인

1. 팀장으로 이미지를 올리고 팀 화면에서 보이는지 본다.
2. 이미지를 지우고 아까 주소가 404인지 본다.
3. 다음 날 04:40 로그에 `팀 이미지 정리: …`가 나오고 실패가 0개인지 본다.

## 5. 되돌렸다가 다시 올릴 때

팀 이미지를 모르는 예전 버전은 팀을 비공개로 바꿔도 이미지 주소를 바꾸지 않는다. 그대로 다시 올리면 공개일 때 알려진 주소가 살아난다. 새 버전이 뜨고 예전 앱이 내려간 뒤 비공개 팀의 주소를 한 번 바꾼다. 파일은 그대로이고 화면에는 새 주소가 나온다.

```sql
UPDATE team
SET image_token = translate(encode(substring(sha256(convert_to(
      gen_random_uuid()::text || gen_random_uuid()::text, 'UTF8')) FROM 1 FOR 24), 'base64'), '+/', '-_')
WHERE is_public = false AND image_token IS NOT NULL AND deleted_at IS NULL;
```

처음 배포할 때와 되돌리지 않고 올릴 때는 하지 않는다.
