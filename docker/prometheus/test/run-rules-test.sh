#!/usr/bin/env bash
# Confere as regras de alerta (M8 E18): `promtool check rules` e `promtool test rules` (docker/prometheus/test/alerts-test.yaml)
# pela imagem oficial do Prometheus, com a tag fixada abaixo (a mesma do serviço prometheus no docker/compose.yaml).
# Sem rede depois do pull da imagem; o diretório docker/prometheus entra só para leitura.
#
#   bash docker/prometheus/test/run-rules-test.sh
set -uo pipefail

PROMETHEUS_IMAGE=${PROMETHEUS_IMAGE:-prom/prometheus:v3.16.0}
dir=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)

promtool() {
    timeout 120 docker run --rm --network none -v "$dir:/w:ro" --entrypoint promtool "$PROMETHEUS_IMAGE" "$@"
}

rc=0
echo "== promtool check rules ($PROMETHEUS_IMAGE)"
promtool check rules /w/alerts.yaml || rc=1
echo "== promtool test rules"
promtool test rules /w/test/alerts-test.yaml || rc=1
[ "$rc" -eq 0 ] && echo "regras de alerta: OK" || echo "regras de alerta: FALHA"
exit "$rc"
