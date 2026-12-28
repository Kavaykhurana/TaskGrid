# Isolated integration audit
Run from the repository root with Docker, OpenSSL, Java keytool and Python 3 available.

```sh
sh test-support/prepare.sh
python3 test-support/protocols.py
LOCAL_CHROME=1 node test-support/oauth-browser.cjs
API_PORT=18085 python3 test-support/failures.py
API_PORT=18085 python3 test-support/scaling.py
```

The project name is taskgrid-audit, with separate databases and volumes. The port is 18085. Its provider fixture only captures local SMTP and OpenAI/OAuth-shaped requests. Generated certificate and trust store files are ignored by Git. The disposable audit password and client values here are fixture data.

The failure driver kills a worker and stops RabbitMQ in the isolated stack. It verifies recovery, duplicates, dead letters, heartbeats and storage. Run it while no other test is mutating that isolated stack. The regular project on 8080 is untouched.

Clean up containers after testing with `docker compose -p taskgrid-audit -f compose.yaml -f compose.audit.yaml down`. Volumes are retained.
