#!/usr/bin/env bash
# Настоящий Qubite рядом с эмулятором: база, сервер и сайт на http://localhost:4180, внутри — Кирилл (owner) и Аня;
# вместо модели — поддельная (model.py).
#
#   apps/android/ci/server.sh <папка архива релиза: bin/qubite и web/>
#
# Нужны Docker и запущенный эмулятор. Отладочная сборка приложения сама узнаёт адрес (src/debug/…/Site.kt),
# а проверки TogetherTest без него пропускаются.
set -euo pipefail
home="$(realpath "$1")"; work="${2:-$(mktemp -d)}"; mkdir -p "$work"; work="$(realpath "$work")"
export DATABASE_URL=postgres://qubite:qubite@127.0.0.1:55434/postgres

docker run -d --name qubite-ci-db -e POSTGRES_USER=qubite -e POSTGRES_PASSWORD=qubite -p 127.0.0.1:55434:5432 pgvector/pgvector:0.8.7-pg18-trixie > /dev/null
# Первый запуск базы — в два приёма, поэтому спрашиваем по сети: там она отвечает только готовая.
until docker exec qubite-ci-db pg_isready -h 127.0.0.1 -U qubite -q; do sleep 1; done
"$home/bin/qubite" migrate
echo 'пароль-для-проверки' | "$home/bin/qubite" owner create --email kirill@qubite.test --name Кирилл --password-stdin
# Аня — с тем же паролем и правом на «Рисование».
docker exec -i qubite-ci-db psql -q -v ON_ERROR_STOP=1 -U qubite -d postgres <<'SQL'
INSERT INTO accounts (id, email, email_verified_at, status, display_name) VALUES ('01900000-0000-7000-8000-000000000002', 'anya@qubite.test', now(), 'active', 'Аня');
INSERT INTO credentials_password (account_id, hash) SELECT '01900000-0000-7000-8000-000000000002', hash FROM credentials_password LIMIT 1;
INSERT INTO module_grants (id, account_id, module_id, can_read, can_write) VALUES (gen_random_uuid(), '01900000-0000-7000-8000-000000000002', 'ink', true, true);
SQL

cat > "$work/Caddyfile" <<'CADDY'
{
	auto_https off
	admin off
}
http://localhost:4180 {
	handle /api/* {
		reverse_proxy 127.0.0.1:18080
	}
	handle {
		root * /srv
		try_files {path} /index.html
		file_server
	}
}
CADDY
# Вместо ds-free — поддельная модель: отвечает известными словами, чтобы проверить путь целиком.
nohup python3 "$(dirname "$0")/model.py" 4999 > "$work/model.log" 2>&1 < /dev/null &
export QUBITE_AI_DS_FREE_URL=http://127.0.0.1:4999/v1 QUBITE_AI_DS_FREE_KEY=check
# Вывод и ввод отвязаны у всей оболочки: иначе она держит их, и шаг с эмулятором ждёт её до самого срока.
(cd "$work" && QUBITE_BIND=127.0.0.1:18080 QUBITE_COOKIE_SECURE=false QUBITE_DATA_DIR="$work/data" exec nohup "$home/bin/qubite" serve) > "$work/server.log" 2>&1 < /dev/null &
docker run -d --name qubite-ci-web --network host -v "$home/web:/srv:ro" -v "$work/Caddyfile:/etc/caddy/Caddyfile:ro" caddy:2 > /dev/null
for _ in $(seq 1 60); do curl -fsS http://localhost:4180/api/ready && break; sleep 1; done
curl -fsS http://localhost:4180/api/ready | grep -q '"status":"ready"'
# Модели ds-free сервер заводит сам, а выбрать их для задач — дело владельца.
docker exec -i qubite-ci-db psql -q -v ON_ERROR_STOP=1 -U qubite -d postgres <<'SQL'
INSERT INTO ai_model_defaults (task, model_id, changed_by) SELECT 'default', 'ds_free:deepseek-v4.1-flash', id FROM accounts WHERE email = 'kirill@qubite.test'
  ON CONFLICT (task) DO UPDATE SET model_id = EXCLUDED.model_id;
INSERT INTO ai_limits (id, scope_kind, account_id, period, metric, limit_value) SELECT gen_random_uuid(), 'user', id, 'day', 'usd', 100000000 FROM accounts;
INSERT INTO ai_limits (id, scope_kind, period, metric, limit_value) VALUES (gen_random_uuid(), 'platform', 'day', 'usd', 100000000);
SQL

# «localhost» — чтобы и для сайта это был безопасный адрес.
adb reverse tcp:4180 tcp:4180
adb shell setprop debug.qubite.site http://localhost:4180
echo; echo "Qubite готов: http://localhost:4180"
