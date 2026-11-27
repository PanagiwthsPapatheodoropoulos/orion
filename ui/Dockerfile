# syntax=docker/dockerfile:1
FROM node:26-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --legacy-peer-deps
COPY . .
RUN npm run build

FROM nginx:1.28-alpine
# Rendered at container start. Helm overrides ORION_API_UPSTREAM with the release-specific Service name.
ENV ORION_API_UPSTREAM=http://ingestion-core:8080 \
    ORION_UI_EDGE= \
    NGINX_ENTRYPOINT_LOCAL_RESOLVERS=true \
    NGINX_LOCAL_RESOLVERS=127.0.0.11 \
    NGINX_ENVSUBST_FILTER="^(ORION_|NGINX_LOCAL_RESOLVERS)"
COPY --from=build /app/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/templates/default.conf.template
EXPOSE 80
HEALTHCHECK --interval=15s --timeout=3s --retries=5 CMD wget -q --spider http://127.0.0.1/healthz || exit 1
