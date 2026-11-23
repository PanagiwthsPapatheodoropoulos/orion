#!/usr/bin/env sh
set -e

if [ -f "/run/secrets/jwt_secret" ]; then
    export ORION_JWT_SECRET="$(cat /run/secrets/jwt_secret)"
fi

if [ -f "/run/secrets/internal_shared_secret" ]; then
    export ORION_INTERNAL_SHARED_SECRET="$(cat /run/secrets/internal_shared_secret)"
fi

# An explicit ORION_JVM_GC_OPTS wins. Otherwise choose by the cgroup memory limit:
# generational ZGC needs headroom, G1 has the smaller footprint below 2 GiB.
if [ -n "${ORION_JVM_GC_OPTS+x}" ]; then
  GC_OPTS="$ORION_JVM_GC_OPTS"
else
  LIMIT=0
  for f in /sys/fs/cgroup/memory.max /sys/fs/cgroup/memory/memory.limit_in_bytes; do
    if [ -r "$f" ]; then LIMIT=$(cat "$f" 2>/dev/null || echo 0); break; fi
  done
  case "$LIMIT" in ''|*[!0-9]*) LIMIT=0 ;; esac
  if [ "$LIMIT" -gt 0 ] && [ "$LIMIT" -lt 2147483648 ]; then
    GC_OPTS="-XX:+UseG1GC"
  else
    GC_OPTS="-XX:+UseZGC -XX:+ZGenerational"
  fi
fi
# shellcheck disable=SC2086
exec java $GC_OPTS \
  -XX:MaxRAMPercentage="${ORION_JVM_MAX_RAM_PERCENT:-75.0}" \
  -XX:+ExitOnOutOfMemoryError \
  $JAVA_OPTS \
  -jar /app/app.jar
