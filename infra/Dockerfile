# Files that the published machine needs. It never runs: the machine copies /urgency out of it.
FROM scratch
COPY compose.yaml /urgency/compose.yaml
COPY infra/compose.cloud.yaml infra/machine.py /urgency/infra/
COPY scripts/runtime.py /urgency/scripts/runtime.py
# Nothing runs in it, so nothing needs root and there is no process to check.
USER 65534:65534
HEALTHCHECK NONE
