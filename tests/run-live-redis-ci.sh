#!/usr/bin/env bash
# Always create a private TLS Redis. Never pass a supplied environment URL to shared-key tests.
set -euo pipefail
cd "$(dirname "$0")/.."
unset REDIS_URL REDIS_LIVE_ALLOW_SHARED_KEYS
work=$(mktemp -d)
container=""
cleanup() {
  if [[ -n "$container" ]]; then docker rm -f "$container" >/dev/null || true; fi
  rm -rf -- "$work"
}
trap cleanup EXIT

# Reuse the JDK's public roots for Maven and add the ephemeral server certificate only here.
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=localhost \
  -addext 'subjectAltName=IP:127.0.0.1,DNS:localhost' \
  -keyout "$work/server.key" -out "$work/server.crt" 2>/dev/null
cp "$JAVA_HOME/lib/security/cacerts" "$work/trust"
chmod u+w "$work/trust"
keytool -importcert -noprompt -alias homeease-test-redis -file "$work/server.crt" \
  -keystore "$work/trust" -storepass changeit
password=$(openssl rand -hex 24)
echo "::add-mask::$password"
container=$(docker run --detach --user "$(id -u):$(id -g)" \
  --publish 127.0.0.1::6380 -v "$work:/tls:ro" redis:7-alpine \
  redis-server --port 0 --tls-port 6380 --tls-cert-file /tls/server.crt \
    --tls-key-file /tls/server.key --tls-ca-cert-file /tls/server.crt \
    --tls-auth-clients no --requirepass "$password" --save "" --appendonly no)
port=$(docker port "$container" 6380/tcp | sed -n 's/^127\.0\.0\.1://p')
[[ "$port" =~ ^[0-9]+$ ]]
for attempt in {1..30}; do
  if docker exec -e REDISCLI_AUTH="$password" "$container" redis-cli --tls \
       --cacert /tls/server.crt -p 6380 ping 2>/dev/null | grep -qx PONG; then break; fi
  if [[ "$attempt" == 30 ]]; then docker logs "$container"; exit 1; fi
  sleep 1
done

export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=$work/trust -Djavax.net.ssl.trustStorePassword=changeit"
export REDIS_URL="rediss://default:$password@127.0.0.1:$port"
export REDIS_LIVE_ALLOW_SHARED_KEYS=true
# All three modules must run even when one suite fails.
failed=0
for module in homeease-tracking-service homeease-dispatch-service .; do
  mvn -B -ntp -f "$module/pom.xml" test '-Dtest=*LiveTest' || failed=1
done
python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET
for folder, minimum in [('homeease-tracking-service',4),('homeease-dispatch-service',2),('.',19)]:
    reports = (Path(folder)/'target/surefire-reports').glob('TEST-*LiveTest.xml')
    cases = [c for report in reports for c in ET.parse(report).iter('testcase')]
    bad = [c.get('name') for c in cases if any(c.find(k) is not None for k in ('skipped','failure','error'))]
    print(f'{folder} executed {len(cases)} Redis integration tests, unsuccessful {bad}')
    if len(cases) < minimum or bad:
        raise SystemExit(1)
PY
exit "$failed"
