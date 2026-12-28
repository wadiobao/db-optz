# syntax=docker/dockerfile:1.7

# ---- Stage 1: Build static Next.js bundle with BuildKit npm cache ----
FROM node:20-alpine AS builder
WORKDIR /app

COPY package.json ./
RUN --mount=type=cache,target=/root/.npm \
    npm install --prefer-offline --no-audit --no-fund

COPY tsconfig.json next.config.mjs tailwind.config.ts postcss.config.mjs ./
COPY src ./src

ENV NEXT_TELEMETRY_DISABLED=1
RUN npm run build

# ---- Stage 2: Ultra-slim non-root Nginx serving static assets + /api reverse proxy (~15 MB) ----
FROM nginx:1.28-alpine-slim AS runtime

COPY nginx.conf /etc/nginx/nginx.conf
COPY --from=builder --chown=nginx:nginx /app/out /usr/share/nginx/html

RUN chown -R nginx:nginx /var/cache/nginx /var/log/nginx /etc/nginx/nginx.conf

USER nginx
EXPOSE 3000

HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=5 \
  CMD wget -qO- http://127.0.0.1:3000/healthz | grep -q ok || exit 1

CMD ["nginx", "-g", "daemon off;"]
