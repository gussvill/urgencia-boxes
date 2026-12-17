FROM nginx:1.30.9-alpine@sha256:e34b30a4e3653605a212b827a52133b54fb40b187547e5899ecd5f0cbe5f9e90
COPY --chmod=0444 nginx.conf /etc/nginx/nginx.conf
COPY --chown=10001:10001 dist/ /opt/urgency/
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=5 \
    CMD ["curl", "-fsS", "--max-time", "2", "http://127.0.0.1:8080/healthz"]
ENTRYPOINT ["nginx", "-g", "daemon off;"]
