#!/usr/bin/env sh
set -e

if [ -f "/run/secrets/jwt_secret" ]; then
    export ORION_JWT_SECRET="$(cat /run/secrets/jwt_secret)"
fi

if [ -f "/run/secrets/internal_shared_secret" ]; then
    export ORION_INTERNAL_SHARED_SECRET="$(cat /run/secrets/internal_shared_secret)"
fi

GC_OPTS="${ORION_JVM_GC_OPTS:--XX:+UseZGC -XX:+ZGenerational}"   # e.g. -XX:+UseG1GC on small containers
# shellcheck disable=SC2086
exec java $GC_OPTS \
  -XX:MaxRAMPercentage="${ORION_JVM_MAX_RAM_PERCENT:-75.0}" \
  -XX:+ExitOnOutOfMemoryError \
  $JAVA_OPTS \
  -jar /app/app.jar
