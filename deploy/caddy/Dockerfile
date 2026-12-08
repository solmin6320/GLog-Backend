# 공식 Caddy에는 요청 빈도 제한이 없어 mholt/caddy-ratelimit 플러그인을 넣어 빌드한다 (2026-12-09 사용자 결정)
FROM caddy:2.10-builder AS builder
RUN xcaddy build --with github.com/mholt/caddy-ratelimit

FROM caddy:2.10
COPY --from=builder /usr/bin/caddy /usr/bin/caddy
