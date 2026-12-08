#!/usr/bin/env bash
# 스텁용 자체 서명 CA · 서버 인증서, 앱용 truststore(JDK 기본 cacerts + 스텁 CA), 가짜 Firebase 서비스 계정을 만든다.
# 결과는 spike/native/out/stub/ (gitignore). 실제 비밀은 만들지 않는다 — 전부 이 스크립트가 새로 만든 키다.
set -euo pipefail
cd "$(dirname "$0")/.."
D=$PWD/out/stub
mkdir -p "$D" && cd "$D"

openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=spike-stub-ca" \
  -keyout ca.key -out ca.crt 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=spike-stub" -keyout server.key -out server.csr 2>/dev/null
printf "subjectAltName=DNS:api.anthropic.com,DNS:oauth2.googleapis.com,DNS:fcm.googleapis.com\n" > san.ext
openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 30 -extfile san.ext -out server.crt 2>/dev/null
cat server.crt ca.crt > server-chain.crt && mv server-chain.crt server.crt

# truststore: temurin 17 cacerts 복사 + 스텁 CA (실제 OpenAI · 네이버 호출도 그대로 되도록)
docker run --rm --entrypoint cat eclipse-temurin:17-jre /opt/java/openjdk/lib/security/cacerts > truststore.jks
keytool -importcert -noprompt -alias spike-stub-ca -file ca.crt -keystore truststore.jks -storepass changeit >/dev/null

# 가짜 Firebase 서비스 계정 (token_uri 는 실제 주소 — 네트워크 별칭이 스텁으로 보낸다)
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out sa.pem 2>/dev/null
python3 - <<'EOF'
import json
key = open("sa.pem").read()
json.dump({
  "type": "service_account", "project_id": "pinq-spike", "private_key_id": "spike",
  "private_key": key, "client_email": "spike@pinq-spike.iam.gserviceaccount.com", "client_id": "1",
  "auth_uri": "https://accounts.google.com/o/oauth2/auth", "token_uri": "https://oauth2.googleapis.com/token",
}, open("sa.json", "w"))
EOF
base64 -i sa.json | tr -d '\n' > sa.b64
echo "ok: $D"
