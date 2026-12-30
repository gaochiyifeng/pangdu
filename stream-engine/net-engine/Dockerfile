# Copyright (c) 2026 PangduStream Authors. MIT License.
# Clean-room self-hosted PangduStream v1 signaling, STUN, and blind E2EE relay server.

FROM golang:1.26-alpine AS builder
WORKDIR /src
COPY go.mod ./
COPY pkg ./pkg
COPY cmd/pangdu-stream-server ./cmd/pangdu-stream-server
RUN CGO_ENABLED=0 GOOS=linux GOARCH=amd64 go build -trimpath -ldflags="-s -w" -o /out/pangdu-stream-server ./cmd/pangdu-stream-server

FROM alpine:3.21
RUN adduser -D -H -u 10001 pangdu
COPY --from=builder /out/pangdu-stream-server /usr/local/bin/pangdu-stream-server
USER pangdu

# TCP 21126: Signaling | UDP 21126 & 3478: RFC 5389 STUN + Punch | TCP 21127: Blind E2EE Relay
EXPOSE 21126/tcp 21126/udp 3478/udp 21127/tcp

ENTRYPOINT ["/usr/local/bin/pangdu-stream-server"]
CMD ["-signal-addr", ":21126", "-stun-addr", ":21126", "-stun-alt-addr", ":3478", "-relay-addr", ":21127"]
