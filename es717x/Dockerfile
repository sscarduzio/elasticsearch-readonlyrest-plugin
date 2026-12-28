ARG ES_VERSION
ARG ROR_VERSION

# gosu 1.20, built from source with a current Go. Scanners report the CVEs of the Go standard library that
# built a binary, so the tianon/gosu binary (Go 1.24.6) gets reported. To clear the reports, bump the
# golang image. The stage runs on the build platform and cross-compiles, so the arm64 leg needs no QEMU.
# The Go module proxy downloads gosu at the commit of the 1.20 tag, and the Go checksum database
# verifies it. golang.org/x/sys is bumped past the version that gosu 1.20 pins (v0.1.0, CVE-2026-39824).
FROM --platform=$BUILDPLATFORM library/golang:1.26.12-alpine@sha256:4d2cf55d41880773be5cf6ad35fbdd53d3555d44e476a7892594482eac973bbe AS gosu
ARG TARGETOS
ARG TARGETARCH
WORKDIR /build
# GOPROXY without ",direct": the build reads only the Go module proxy, never GitHub. A retry covers a
# short proxy failure.
# -ldflags '-d -w' are the linker flags of the upstream gosu build.
RUN go mod init gosu-build \
    && for attempt in 1 2 3 4 5; do \
         GOPROXY=https://proxy.golang.org \
           go get github.com/tianon/gosu@29b939aa5bd4dc588af765b8248f6e39150d2565 golang.org/x/sys@v0.44.0 \
           && break; \
         [ "$attempt" -eq 5 ] && exit 1; \
         echo "go get failed (attempt $attempt), retrying in $((attempt * 10))s"; sleep $((attempt * 10)); \
       done \
    && CGO_ENABLED=0 GOOS=$TARGETOS GOARCH=$TARGETARCH \
       go build -trimpath -ldflags '-d -w' -o /usr/local/bin/gosu github.com/tianon/gosu

FROM docker.elastic.co/elasticsearch/elasticsearch:${ES_VERSION}
COPY --from=gosu /usr/local/bin/gosu /usr/local/bin/gosu

ARG ES_VERSION
ARG ROR_VERSION

ENV KIBANA_USER_PASS=kibana
ENV ADMIN_USER_PASS=admin

USER root

RUN chmod +x /usr/local/bin/gosu \
    && gosu --version \
    && gosu nobody true

USER elasticsearch

# ROR is installed by laying the plugin straight onto disk (equivalent to `elasticsearch-plugin install
# --batch`, which just unzips the flat plugin files into plugins/readonlyrest/ — ES discovers the plugin
# by scanning that dir at boot). This avoids the QEMU-emulated install RUN and splits ROR into:
#
#   * a fat, version-INDEPENDENT layer (the fixed-version dependency jars + entitlement-policy.yaml);
#   * a thin, per-version layer — plugin-descriptor.properties (whose `elasticsearch.version` ES enforces
#     to equal the node version), the ES-version-stamped dependency jars (elasticsearch-rest-client, and
#     transport-netty4-client on es6x/es7x) and the ROR module code jar (its name + ror-build-info carry
#     the ES version). A couple MB unique per ES version.
#
# `--link` is essential here: it builds each layer independently of the (per-ES-version) base chain, so
# the fat ROR layer gets the SAME content digest for every version of this module. The registry then
# stores that ~100 MB blob ONCE and every per-version image just references it (verified: identical layer
# digest across different ES bases). `--chown` must be numeric (1000:0) because --link can't resolve
# names against the base image.
COPY --link --chown=1000:0 payload/ /usr/share/elasticsearch/plugins/readonlyrest/
COPY --link --chown=1000:0 per-version/ /usr/share/elasticsearch/plugins/readonlyrest/

COPY init-readonlyrest.yml /usr/share/elasticsearch/config/readonlyrest.yml
COPY ror-entrypoint.sh /usr/local/bin/ror-entrypoint.sh

ENTRYPOINT ["/bin/tini", "--", "/usr/local/bin/ror-entrypoint.sh"]
