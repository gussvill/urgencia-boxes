# Files that the published machine needs. It is never run: the machine copies /urgency out of it.
FROM scratch
COPY compose.yaml /urgency/compose.yaml
COPY infra/compose.cloud.yaml infra/machine.py /urgency/infra/
COPY scripts/runtime.py /urgency/scripts/runtime.py
