#!/usr/bin/env bash
set -euo pipefail

CONTAINER=${RLS_PG_CONTAINER:-rls-verify-pg}
DATABASE=${RLS_DATABASE:-haawks}
APP_ROLE=${RLS_APP_ROLE:-haawks_app}
APP_PASSWORD=${RLS_APP_PASSWORD:-haawks_app}

sql_runtime() {
  docker exec "$CONTAINER" bash -lc "PGPASSWORD='$APP_PASSWORD' psql -h 127.0.0.1 -U '$APP_ROLE' -d '$DATABASE' -v ON_ERROR_STOP=1 -Atc \"$1\""
}

docker exec "$CONTAINER" psql -U postgres -d "$DATABASE" -v ON_ERROR_STOP=1 -c \
  "ALTER ROLE $APP_ROLE PASSWORD '$APP_PASSWORD';" >/dev/null

A="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
B="bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
FIRMA="10000000-0000-0000-0000-000000000001"
FIRMB="20000000-0000-0000-0000-000000000001"
CLIENTA="11000000-0000-0000-0000-000000000001"
CLIENTB="21000000-0000-0000-0000-000000000001"

missing=$(sql_runtime "SELECT set_config('app.current_tenant','',false), set_config('app.current_firm','',false); SELECT count(*) FROM tenant_common.client_parties;")
[[ "$missing" == *"0" ]] || { echo "FAIL: missing tenant context was not fail-closed"; exit 1; }

own_a=$(sql_runtime "SELECT set_config('app.current_tenant','$A',false), set_config('app.current_firm','$FIRMA',false); SELECT count(*) FROM tenant_common.client_parties WHERE id='$CLIENTA';")
own_b=$(sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); SELECT count(*) FROM tenant_common.client_parties WHERE id='$CLIENTB';")
[[ "$own_a" == *"1" && "$own_b" == *"1" ]] || { echo "FAIL: tenant own-row reads failed"; exit 1; }

own_firm_client=$(sql_runtime "SELECT set_config('app.current_tenant','$A',false), set_config('app.current_firm','$FIRMA',false); SELECT count(*) FROM tenant_common.clients WHERE id='$CLIENTA';")
cross_firm_client=$(sql_runtime "SELECT set_config('app.current_tenant','$A',false), set_config('app.current_firm','$FIRMB',false); SELECT count(*) FROM tenant_common.clients WHERE id='$CLIENTA';")
[[ "$own_firm_client" == *"1" && "$cross_firm_client" == *"0" ]] || { echo "FAIL: firm RLS allowed or hid the wrong client"; exit 1; }

cross_read=$(sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); SELECT count(*) FROM tenant_common.client_parties WHERE id='$CLIENTA';")
[[ "$cross_read" == *"0" ]] || { echo "FAIL: cross-tenant SELECT returned data"; exit 1; }

if sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); INSERT INTO tenant_common.client_parties (id,tenant_id,firm_id,name) VALUES ('31000000-0000-0000-0000-000000000001','$A','$FIRMA','Cross Insert');" >/dev/null 2>&1; then
  echo "FAIL: cross-tenant INSERT succeeded"
  exit 1
fi

cross_update=$(sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); UPDATE tenant_common.client_parties SET name='HACK' WHERE id='$CLIENTA'; SELECT count(*) FROM tenant_common.client_parties WHERE id='$CLIENTA' AND name='HACK';")
[[ "$cross_update" == *"0" ]] || { echo "FAIL: cross-tenant UPDATE succeeded"; exit 1; }

cross_delete=$(sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); DELETE FROM tenant_common.client_parties WHERE id='$CLIENTA';")
[[ "$cross_delete" == *"DELETE 0" ]] || { echo "FAIL: cross-tenant DELETE succeeded"; exit 1; }

if sql_runtime "SELECT set_config('app.current_tenant','$B',false), set_config('app.current_firm','$FIRMB',false); INSERT INTO tenant_common.client_files (id,tenant_id,firm_id,client_id,name) VALUES ('42000000-0000-0000-0000-000000000001','$B','$FIRMB','$CLIENTA','Cross FK');" >/dev/null 2>&1; then
  echo "FAIL: cross-tenant foreign key insert succeeded"
  exit 1
fi

printf 'PASS: tenant + firm RLS, own-row SELECT, cross-tenant SELECT/INSERT/UPDATE/DELETE/FK, and missing-context checks\n'
