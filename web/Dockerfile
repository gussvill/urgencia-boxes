FROM registry.access.redhat.com/ubi10/nginx-126:10.3@sha256:8ee0d86bc3400b99bacdf4643609e045010019ec5b8ae07cf1f41232bcbd102d
COPY --chmod=0444 nginx.conf /etc/nginx/nginx.conf
COPY --chown=10001:10001 dist/ /opt/urgency/
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=5 \
    CMD ["curl", "-fsS", "--max-time", "2", "http://127.0.0.1:8080/healthz"]
ENTRYPOINT ["nginx", "-e", "stderr", "-g", "daemon off;"]
