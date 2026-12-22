#!/usr/bin/env bash
#
# Runs maven and retries only when the build died resolving artifacts.
#
# A CI run starts about a hundred jobs at once, and Maven Central answers some of them with
# 429 Too Many Requests (the resolver retries that, see .mvn/maven.config) and some with a
# plain "absent" for an artifact that exists, which maven treats as final and never retries.
# Either way the job dies before a single test has run. Everything else - a compile error, a
# failing test - fails immediately, so a retry can never hide a broken build.
#
# Usage: .github/scripts/mvn-retry.sh <maven arguments...>
#   MVN_RETRY_ATTEMPTS  how often to run maven at most (default 3)
#   MVN_RETRY_DELAY     seconds to wait between attempts (default 60)
set -uo pipefail

ATTEMPTS="${MVN_RETRY_ATTEMPTS:-3}"
DELAY="${MVN_RETRY_DELAY:-60}"

# the messages maven prints when it could not get an artifact, in any of its flavours
RESOLUTION_FAILURE='Could not resolve dependencies|Non-resolvable parent POM|Could not transfer artifact|Could not find artifact|could not be resolved'

log="$(mktemp)"
trap 'rm -f "${log}"' EXIT

for attempt in $(seq 1 "${ATTEMPTS}"); do
	if mvn "$@" 2>&1 | tee "${log}"; then
		exit 0
	fi

	if ! grep -qE "${RESOLUTION_FAILURE}" "${log}"; then
		echo "::error::maven failed, and not on artifact resolution - not retrying"
		exit 1
	fi

	if [ "${attempt}" -lt "${ATTEMPTS}" ]; then
		echo "::warning::maven could not resolve artifacts (attempt ${attempt}/${ATTEMPTS}), retrying in ${DELAY}s"
		sleep "${DELAY}"
	fi
done

echo "::error::maven could not resolve artifacts in ${ATTEMPTS} attempts"
exit 1
