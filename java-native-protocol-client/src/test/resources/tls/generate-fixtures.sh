#!/usr/bin/env bash
# Regenerate synthetic TLS test stores with Kubling CLI (`kdv cert create`).
# Every store password and private-key password is changeit. Key entries use
# RSA 2048 and contain the leaf, intermediate CA and root CA certificates.
#
# Outputs:
#   server.p12: alias kubling_server, CN=Kubling Server, server-auth EKU,
#               DNS:localhost and IP:127.0.0.1 SANs.
#   client.p12: alias kubling_client, CN=Kubling Client, client-auth EKU.
#   truststore.p12: public root CA, alias server-ca, for clients.
#   server-truststore.p12: same public root CA, alias client-ca, for the server.
#   unrelated-truststore.p12: independent root CA for trust-rejection tests.
#   expired-server.p12: alias kubling_server, expired server key and chain.
#   expired-truststore.p12: its separate expired root CA, for expiry tests.
# CA private keys stay inside the CLI. The JKS password test repackages these
# credentials with the JDK KeyStore API.
#
# Requires Linux, a C compiler and OpenSSL. Run from the repository root.
# Install kubling-cli from the official APT repository, then run:
#   kdv --version
#   bash java-native-protocol-client/src/test/resources/tls/generate-fixtures.sh
# Or use an official container with an explicit release tag or digest:
#   docker pull docker.io/kubling/kubling-cli:26.5
#   KDV_IMAGE=docker.io/kubling/kubling-cli:26.5 \
#       bash java-native-protocol-client/src/test/resources/tls/generate-fixtures.sh
# The container uses the host UID/GID and a temporary /workspace bind mount.
# Certificate generation does not require the Docker socket in the container.
# Installation: https://docs.kubling.com/cli/install
# APT setup: https://docs.kubling.com/install/debian
# Commands: https://docs.kubling.com/cli/certificates
#
# Issuance uses 2025-01-01 UTC with 36500 validity days for normal stores and
# 2000-01-01 UTC with 365 days for the expired hierarchy. The CLI backdates
# notBefore by 60 seconds. A temporary preload library fixes realtime only
# inside CLI subprocesses; it is removed afterwards. Maven and TLS tests use
# the real clock. Leaf expiry is checked before any store is replaced.
# Keys and serials are random, so regenerated files differ.
# This is a maintenance step; tests consume the checked-in stores.

set -euo pipefail
umask 077

# Maintenance only: tests consume the checked-in stores and do not run this script.
fixture_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

if [[ -n ${KDV_IMAGE:-} ]]; then
    command -v docker > /dev/null
    cli_root=/workspace
else
    kdv_command=$(command -v "${KDV:-kdv}") || {
        printf 'Install kubling-cli from the Kubling APT repository or set KDV_IMAGE to its official image.\n' >&2
        exit 1
    }
    cli_root=$scratch
fi
command -v openssl > /dev/null

# The CLI accepts positive validity days only. Fix realtime inside its child
# process to issue expired fixtures, leaving monotonic time and the host alone.
cat > "$scratch/fixture-clock.c" <<'C'
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdlib.h>
#include <sys/time.h>
#include <time.h>

static time_t fixture_time(void) {
    const char *digits = getenv("KUBLING_TLS_FIXTURE_EPOCH");
    time_t epoch = 0;
    while (*digits != '\0') {
        epoch = epoch * 10 + (*digits++ - '0');
    }
    return epoch;
}

int clock_gettime(clockid_t clock, struct timespec *value) {
    if (clock == CLOCK_REALTIME) {
        value->tv_sec = fixture_time();
        value->tv_nsec = 0;
        return 0;
    }
    int (*original)(clockid_t, struct timespec *) = dlsym(RTLD_NEXT, "clock_gettime");
    return original(clock, value);
}

int gettimeofday(struct timeval *value, void *zone) {
    value->tv_sec = fixture_time();
    value->tv_usec = 0;
    if (zone != NULL) {
        ((struct timezone *) zone)->tz_minuteswest = 0;
        ((struct timezone *) zone)->tz_dsttime = 0;
    }
    return 0;
}

time_t time(time_t *value) {
    time_t now = fixture_time();
    if (value != NULL) {
        *value = now;
    }
    return now;
}
C
"${CC:-cc}" -Wall -Wextra -Werror -shared -fPIC "$scratch/fixture-clock.c" -ldl -o "$scratch/fixture-clock.so"

run_cli() {
    local epoch="$1"
    shift
    if [[ -n ${KDV_IMAGE:-} ]]; then
        docker run --rm --network none \
            --user "$(id -u):$(id -g)" \
            --mount "type=bind,source=$scratch,target=/workspace" \
            --workdir /workspace \
            --env "KUBLING_TLS_FIXTURE_EPOCH=$epoch" \
            --env LD_PRELOAD=/workspace/fixture-clock.so \
            "$KDV_IMAGE" "$@"
    else
        env KUBLING_TLS_FIXTURE_EPOCH="$epoch" LD_PRELOAD="$scratch/fixture-clock.so" \
            "$kdv_command" "$@"
    fi
}

run_cli 1735689600 --version
run_cli 1735689600 cert create --help > "$scratch/cert-create-help.txt"

generate() {
    local directory="$cli_root/$1"
    mkdir -- "$scratch/$1"
    run_cli "$2" --quiet cert create \
        --validity "$3" --san localhost,127.0.0.1 \
        --serverPass changeit --clientPass changeit \
        --server "$directory/server.p12" \
        --serverTrust "$directory/server-truststore.p12" \
        --clientCred "$directory/client.p12" \
        --client "$directory/truststore.p12"
}

generate main 1735689600 36500       # 2025-01-01 UTC
generate unrelated 1735689600 36500
generate expired 946684800 365       # 2000-01-01 UTC

# Verify parsing and expiry against the real clock before replacing any fixture.
for name in main unrelated expired; do
    openssl pkcs12 -in "$scratch/$name/server.p12" -passin pass:changeit \
        -clcerts -nokeys -out "$scratch/$name/server.pem"
    openssl x509 -in "$scratch/$name/server.pem" -noout
done
openssl x509 -in "$scratch/main/server.pem" -noout -checkend 0 > /dev/null
openssl x509 -in "$scratch/unrelated/server.pem" -noout -checkend 0 > /dev/null
if openssl x509 -in "$scratch/expired/server.pem" -noout -checkend 0 > /dev/null; then
    printf 'The CLI did not issue an expired fixture; existing stores were preserved.\n' >&2
    exit 1
fi

# CA keys never leave the CLI.
for store in server client truststore server-truststore; do
    install -m 0644 "$scratch/main/$store.p12" "$fixture_dir/$store.p12"
done
install -m 0644 "$scratch/unrelated/truststore.p12" "$fixture_dir/unrelated-truststore.p12"
install -m 0644 "$scratch/expired/server.p12" "$fixture_dir/expired-server.p12"
install -m 0644 "$scratch/expired/truststore.p12" "$fixture_dir/expired-truststore.p12"
