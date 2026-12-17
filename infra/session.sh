# Start of each block of docs/aws.md, read with: . infra/session.sh
# The private folder, the region of the whole definition and the account of the credentials, compared with the one
# written in the private folder. Each order of publish.py compares it again, so a block never depends on an earlier one.
export PRIVADO="${PRIVADO:-$HOME/urgencia-publicacion}" AWS_DEFAULT_REGION=us-east-1
if [ -z "${AWS_PROFILE:-}" ]; then
  echo "Choose the profile of the authorized account first: export AWS_PROFILE=<perfil-autorizado>" >&2
  return 1
fi
python3 infra/publish.py account
