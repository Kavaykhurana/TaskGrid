#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
mkdir -p test-support/certs
if [ ! -s test-support/certs/truststore.p12 ] || ! openssl x509 -checkend 60 -noout -in test-support/certs/cert.pem; then
  if [ -s test-support/certs/truststore.p12 ]; then keytool -delete -alias fixture -keystore test-support/certs/truststore.p12 -storepass auditpass; fi
  openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=fixture -addext subjectAltName=DNS:fixture -keyout test-support/certs/key.pem -out test-support/certs/cert.pem
  keytool -importcert -noprompt -alias fixture -file test-support/certs/cert.pem -keystore test-support/certs/truststore.p12 -storepass auditpass
fi
API_PORT=18085 docker compose -p taskgrid-audit -f compose.yaml -f compose.audit.yaml up -d --wait
