# 공식 Caddy에는 요청 빈도 제한이 없어 mholt/caddy-ratelimit 플러그인을 넣어 빌드한다 (2026-12-09 사용자 결정)
# Caddy와 플러그인 버전을 고정한다(빌드마다 같은 결과)
FROM caddy:2.10.2-builder AS builder
RUN xcaddy build v2.10.2 --with github.com/mholt/caddy-ratelimit@v0.1.0

FROM caddy:2.10.2
COPY --from=builder /usr/bin/caddy /usr/bin/caddy
