#!/bin/sh
# The app reads a key *file* from GOOGLE_APPLICATION_CREDENTIALS. On Heroku a
# buildpack writes that file from a config var; do the same here at startup.
set -eu
if [ -n "${GOOGLE_CREDENTIALS:-}" ]; then
  umask 077
  printf '%s' "$GOOGLE_CREDENTIALS" > /tmp/google-credentials.json
  export GOOGLE_APPLICATION_CREDENTIALS=/tmp/google-credentials.json
fi
exec java -XX:MaxRAMPercentage=70 -jar FhirConverterApp.jar
