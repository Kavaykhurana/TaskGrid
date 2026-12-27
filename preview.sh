#!/bin/sh
set -eu
if [ -z "${SPRING_DATASOURCE_URL:-}" ]; then
  export PGDATA=/tmp/taskgrid-db
  export SPRING_DATASOURCE_USERNAME=postgres
  export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/postgres
  if [ ! -f "$PGDATA/PG_VERSION" ]; then
    initdb --auth-local=trust --auth-host=reject --encoding=UTF8 --locale=C >/dev/null
    sed -i '1i host all all 127.0.0.1/32 scram-sha-256' "$PGDATA/pg_hba.conf"
  fi
  pg_ctl -D "$PGDATA" -o "-h 127.0.0.1 -c shared_buffers=16MB -c max_connections=20" -w start
  SPRING_DATASOURCE_PASSWORD=$(head -c 32 /dev/urandom | base64)
  export SPRING_DATASOURCE_PASSWORD
  printf "ALTER ROLE postgres PASSWORD '%s';\n" "$SPRING_DATASOURCE_PASSWORD" | psql -X -v ON_ERROR_STOP=1
fi
exec /opt/java/openjdk/bin/java -jar /app/taskgrid.jar
