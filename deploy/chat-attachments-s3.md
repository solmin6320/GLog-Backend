# 채팅 사진 · 파일 첨부(S3) 켜기

기능명세서 12장 '첨부'(2026-12-12 사용자 결정). `CHAT_S3_BUCKET`이 비어 있으면 첨부만 꺼지고(발급 시 `CHAT_ATTACHMENT_UNAVAILABLE`) 앱과 기존 채팅은 그대로 동작한다.
아래는 운영에서 첨부를 켤 때 사람이 AWS 콘솔(또는 CLI)에서 한 번 하는 일이다. 서버는 키를 저장하지 않고 EC2 인스턴스 역할로 S3를 부른다.

## 1. 버킷 만들기

- 리전: 서울(`ap-northeast-2`). 이름 예: `glog-chat-attachments-<임의 접미사>`
- 퍼블릭 액세스 차단: **4개 모두 켬**
- 객체 소유권: ACL 비활성화(버킷 소유자 강제)
- 기본 암호화: SSE-S3
- 버전 관리: **끔** (켜면 지운 객체가 이전 버전으로 남는다)

채팅 첨부가 쓰는 키는 `chat/{teamId}/{channelId}/{uuid}` 하나뿐이다. 같은 버킷의 `team/`은 팀 이미지가 쓴다([team-images-s3.md](team-images-s3.md)). 원래 파일 이름은 키에 넣지 않는다.

## 2. CORS

브라우저가 presigned 주소로 바로 PUT하고, 필요하면 GET한다. 버킷 → 권한 → CORS에 넣는다.

```json
[
  {
    "AllowedOrigins": ["https://glog-front.vercel.app"],
    "AllowedMethods": ["PUT", "GET"],
    "AllowedHeaders": ["content-type", "if-none-match"],
    "ExposeHeaders": ["ETag"],
    "MaxAgeSeconds": 3600
  }
]
```

- `Content-Length`는 브라우저가 파일 크기로 채우므로 허용 헤더에 넣지 않아도 된다.
- 웹 주소가 바뀌면 `AllowedOrigins`도 바꾼다(`WEB_BASE_URL`과 같은 값).
- 앱(네이티브)은 CORS를 거치지 않는다.

## 3. 인스턴스 역할 권한

EC2에 붙은 인스턴스 역할에 아래 인라인 정책을 더한다(`BUCKET`을 버킷 이름으로 바꾼다).

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ChatAttachmentObjects",
      "Effect": "Allow",
      "Action": ["s3:PutObject", "s3:GetObject", "s3:DeleteObject"],
      "Resource": "arn:aws:s3:::BUCKET/chat/*"
    },
    {
      "Sid": "ChatAttachmentList",
      "Effect": "Allow",
      "Action": "s3:ListBucket",
      "Resource": "arn:aws:s3:::BUCKET",
      "Condition": { "StringLike": { "s3:prefix": ["chat/*"] } }
    }
  ]
}
```

- `PutObject`: presigned PUT이 이 역할 이름으로 서명된다.
- `GetObject`: 보낼 때 크기 확인(HeadObject)·앞 16바이트 읽기, 그리고 보기 주소.
- `DeleteObject`: 메시지·채널·팀 삭제와 매일 정리(04:30). 여러 개 지우기(DeleteObjects)도 이 권한을 쓴다.
- `ListBucket`(chat/ 접두사만): 채널·팀 삭제 때 접두사째 지우기.
- 이 정책으로는 없는 객체를 확인하면 404가 아니라 403이 온다. 서버는 이것을 "올리지 않은 파일"로 보고 경고 로그를 남긴다.
- (권장, 보안 검토 L-4) 덮어쓰기 금지를 서버 서명에만 기대지 않으려면 첫 문장의 PutObject를 따로 떼어 조건 `{ "StringEquals": { "s3:if-none-match": "*" } }`을 건다. `If-None-Match: *` 헤더가 없는 PUT은 거부된다.
- 이 역할에는 S3(위 범위)와 CD용 SSM 밖의 권한을 더하지 않는다. 홉 제한 2(4장)로 같은 호스트의 모든 컨테이너(Caddy 포함)가 이 역할 자격 증명을 받을 수 있기 때문이다(보안 검토 L-4, 위험 수용).

### 버킷 정책: TLS 강제 (권장, 보안 검토 L-4)

버킷 → 권한 → 버킷 정책에 넣는다. 평문 HTTP 주소로 부르는 실수를 막는다.

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "DenyInsecureTransport",
      "Effect": "Deny",
      "Principal": "*",
      "Action": "s3:*",
      "Resource": ["arn:aws:s3:::BUCKET", "arn:aws:s3:::BUCKET/*"],
      "Condition": { "Bool": { "aws:SecureTransport": "false" } }
    }
  ]
}
```

## 4. 컨테이너에서 인스턴스 역할 쓰기

앱은 Docker 컨테이너 안에서 돈다. IMDSv2 응답이 컨테이너까지 닿도록 인스턴스 메타데이터 홉 제한을 2로 둔다.

- 콘솔: EC2 → 인스턴스 → 작업 → 인스턴스 설정 → 인스턴스 메타데이터 옵션 수정 → IMDSv2 필수, 홉 제한 **2**
- CLI(참고): `aws ec2 modify-instance-metadata-options --instance-id <id> --http-tokens required --http-put-response-hop-limit 2 --http-endpoint enabled`

## 5. 서버 설정

EC2의 `deploy/.env`에 넣고 앱을 다시 띄운다.

```
CHAT_S3_BUCKET=<버킷 이름>
CHAT_S3_REGION=ap-northeast-2
# 회원당 하루(KST 자정 기준) 업로드 총량(바이트). 이 줄이 없으면 200MB
# CHAT_ATTACHMENT_DAILY_BYTES=209715200
```

- 하루 총량은 Redis(ElastiCache) 키 `chatupload:{memberId}:{yyyyMMdd}`(2일 뒤 만료)에 발급할 때 신고 크기로 더한다. 안 올리고 버린 발급도 그날 총량에 든다. 넘으면 `CHAT_ATTACHMENT_DAILY_LIMIT_EXCEEDED`(429, `extensions.retryAfterSeconds`는 다음 자정까지 초). Redis가 응답하지 않으면 발급을 `CHAT_ATTACHMENT_UNAVAILABLE`로 거부한다.

기동 로그에 `채팅 이미지 첨부를 켭니다. (region=ap-northeast-2)`가 나오면 켜진 것이다. 버킷이 비어 있으면 `CHAT_S3_BUCKET이 없어 채팅 이미지 첨부를 끕니다.`가 나온다.

## 6. 프론트 확인 사항

- 업로드: `createChatAttachmentUpload` → 받은 `uploadUrl`에 `requiredHeaders`를 그대로 실어 파일 본문을 PUT(5분 안). 412는 같은 주소로 이미 올라간 것이다.
- 보내기: `sendChatMessage(..., attachmentIds: [...])`, 4장까지.
- 보기 주소 도메인은 `https://<버킷>.s3.ap-northeast-2.amazonaws.com`이다. 웹 CSP에 `img-src`가 있으면 이 도메인을 더한다.

## 7. 켜기 전에: 요금 경보 (보안 검토 M-1, 켜기 전 필수 권장)

보기 주소(presigned GET, 1시간)는 S3로 바로 가서 Caddy IP당 제한과 업로드 하루 총량에 걸리지 않는다. 주소를 반복해서 받으면 S3 → 인터넷 전송 요금(서울 약 $0.126/GB)이 쌓일 수 있다. 막는 장치는 아직 없으므로 알리는 장치를 먼저 건다.

1. AWS Budgets: 결제 → 예산 → 비용 예산(월). 예상액의 80%·100%에 메일 경보를 건다.
2. S3 요청 지표: 버킷 → 지표 → 요청 지표 → 필터 만들기(접두사 `chat/`). 유료 CloudWatch 지표(`BytesDownloaded` 등)가 켜진다.
3. CloudWatch 경보: `AWS/S3` `BytesDownloaded`(BucketName, FilterId) 합계가 1시간에 예: 5GB를 넘으면 메일. 평소 사용량을 본 뒤 값을 맞춘다.
4. 경보가 오면: `deploy/.env`의 `CHAT_S3_BUCKET`을 비우고 재기동하면 첨부 발급·보기 주소가 멈춘다(이미 나간 주소는 최대 1시간 유효).

나중에 검토할 것(새 AWS 자원이라 사용자 결정): 보기 주소 유효 시간 단축(10~15분), CloudFront + 서명 주소 + WAF 빈도 제한.

## 8. 알려진 제약

- `X-Content-Type-Options: nosniff`는 S3가 붙이지 않는다(presigned GET으로 넣을 수 없음). 보기 주소는 저장 형식(`image/*`)과 `inline; filename="image.<확장자>"`를, 이미지가 아닌 파일은 `application/octet-stream`과 `attachment; filename=…; filename*=UTF-8''…`를 서명해 업로더가 PUT 때 실은 Content-Type·Content-Disposition을 덮어쓴다(보안 검토 L-1). 응답 출처가 S3 도메인이라 앱 출처의 토큰·저장소에는 닿지 않는다. 막아야 하면 CloudFront 응답 헤더 정책으로 붙인다.
- 악성 파일은 검사하지 않는다(2026-12-29 사용자 결정). 실행 파일은 확장자와 앞부분 4,096바이트로 거르지만, 압축 파일 안에 든 것과 문서의 매크로는 거르지 못한다.
- 04:30 정리(보안 검토 L-3)
  - 고아 판정이 붙이기와 메시지 저장 사이(수 ms)에 겹치면 그 첨부를 지울 수 있다. 확률이 아주 낮고 보안 영향은 없다(이미지가 빈 목록으로 보임).
  - 고아 판정은 날마다 붙은 첨부 전체를 훑는다. 메시지를 계속 보관하므로 일이 점점 늘어난다. 규모가 커지면 붙인 지 몇 분 안 된 첨부를 건너뛰고, 접두사로 지운 범위는 키별 삭제를 생략하도록 고친다.
  - 첨부가 많은 팀·채널을 지우면 키별 삭제가 단일 스레드에서 몇 분 걸릴 수 있다. 대기열(500)이 차면 건너뛰고 다음 날 정리가 지운다(로그가 남는다).
- S3 호출은 연결 3초, 시도 5초, 재시도 포함 10초에 끊는다(보안 검토 L-2). S3가 느리면 보내기·발급은 `CHAT_ATTACHMENT_UNAVAILABLE`로 끝난다.