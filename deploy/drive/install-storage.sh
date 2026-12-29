#!/usr/bin/env bash
# Ставит и обновляет «кладовщика» Диска (`qubite storage-agent`) на сервере-хранилище.
# Запускается на основном сервере от root:
#
#   install-storage.sh              — поставить или обновить бинарник и проверить связь
#   install-storage.sh --if-changed — то же; режим таймера qubite-drive-sync.timer
#   install-storage.sh --check      — только проверить связь с кладовщиком через туннель
#   install-storage.sh --rollback   — вернуть прошлый бинарник на хранилище
#   install-storage.sh --status     — что стоит здесь и на хранилище
#
# Хранилище доступно по `ssh storage` (root). Там лежат:
#   /opt/qubite-drive/bin/qubite       — текущий бинарник (рядом qubite.prev — прошлый,
#                                        qubite.failed — не прошедший проверку);
#   /mnt/storage/qubite/drive          — данные «Диска» (владелец qubite-drive);
#   qubite-storage-agent.service       — служба кладовщика на 127.0.0.1:9290.
# Чужое (backups, git, /mnt/storage/qubite) скрипт не трогает и ничего не удаляет:
# не прошедший проверку бинарник остаётся как qubite.failed, и таймер (--if-changed)
# больше его не ставит — повторяет только ручной запуск или новая сборка сервера.
#
# Секрет хранилища берётся из /etc/qubite/pi.env (QUBITE_DRIVE_STORAGE_SECRET) и
# никуда не печатается: curl получает заголовки через stdin-конфиг, не через argv.
# Значения в pi.env можно писать в кавычках и с пробелами по краям — как у systemd.
set -euo pipefail

LOCAL_BIN="${QUBITE_DRIVE_LOCAL_BIN:-/opt/qubite/current/bin/qubite}"
PI_ENV="${QUBITE_DRIVE_PI_ENV:-/etc/qubite/pi.env}"
SSH_TARGET="${QUBITE_STORAGE_SSH:-storage}"
LOCK_FILE="${QUBITE_DRIVE_LOCK:-/run/qubite-drive-install.lock}"
DEFAULT_URL=http://127.0.0.1:18089
SPACE_WAIT_SECS=20
SPACE_CHECK_TRIES=2
SPACE_CURL_TIMEOUT=10

STORAGE_URL="$DEFAULT_URL"
SECRET=""
SPACE_FREE_GB=0
SPACE_TOTAL_GB=0

step() { echo "==> $*"; }
die() { echo "ошибка: $*" >&2; exit 1; }
# ssh без запроса пароля и с коротким ожиданием: таймер не должен висеть на мёртвом хранилище.
remote() { ssh -o BatchMode=yes -o ConnectTimeout=10 "$SSH_TARGET" "$@"; }

need_cmds() {
    local cmd
    for cmd in "$@"; do
        if ! command -v "$cmd" >/dev/null 2>&1; then
            die "нет команды $cmd"
        fi
    done
}

# Значение из pi.env как читает systemd: без пробелов по краям и без пары внешних кавычек.
env_value() {
    local line=""
    if [[ -r $PI_ENV ]]; then
        line="$(sed -n "s/^$1=//p" "$PI_ENV" 2>/dev/null | tail -1)"
    fi
    line="${line#"${line%%[![:space:]]*}"}"
    line="${line%"${line##*[![:space:]]}"}"
    if ((${#line} >= 2)); then
        case "$line" in
            \"*\"|\'*\') line="${line:1:${#line}-2}" ;;
        esac
    fi
    if [[ -n $line ]]; then
        printf '%s\n' "$line"
    fi
}

load_env() {
    local url
    url="$(env_value QUBITE_DRIVE_STORAGE_URL)"
    STORAGE_URL="${url:-$DEFAULT_URL}"
    STORAGE_URL="${STORAGE_URL%/}"
    SECRET="$(env_value QUBITE_DRIVE_STORAGE_SECRET)"
}

need_env() {
    [[ -f $PI_ENV ]] || die "нет файла настроек $PI_ENV"
    [[ -r $PI_ENV ]] || die "нет доступа к файлу настроек $PI_ENV — запускать от root"
    load_env
    [[ -n $SECRET ]] || die "нет QUBITE_DRIVE_STORAGE_SECRET в $PI_ENV"
    ((${#SECRET} >= 32)) || die "QUBITE_DRIVE_STORAGE_SECRET в $PI_ENV короче 32 знаков"
}

# Ответ кладовщика на /v1/space: 0 и SPACE_FREE_GB/SPACE_TOTAL_GB или 1.
space_answer() {
    local body free total
    if ! body="$(printf 'header = "Authorization: Bearer %s"\nheader = "X-Qubite-Storage: 1"\n' "$SECRET" \
        | curl -fsS --noproxy '*' -m "$SPACE_CURL_TIMEOUT" -K - "$STORAGE_URL/v1/space" 2>/dev/null)"; then
        return 1
    fi
    if ! jq -e '(.total|type=="number") and (.free|type=="number") and (.total > 0)' >/dev/null <<<"$body"; then
        return 1
    fi
    free="$(jq -r '.free | floor' <<<"$body")" || return 1
    total="$(jq -r '.total | floor' <<<"$body")" || return 1
    SPACE_FREE_GB=$((free / 1024 / 1024 / 1024))
    SPACE_TOTAL_GB=$((total / 1024 / 1024 / 1024))
    return 0
}

# Ждать ответа кладовщика: до $1 попыток с паузой в секунду.
wait_space() {
    local attempts="$1" attempt
    for ((attempt = 1; attempt <= attempts; attempt++)); do
        if space_answer; then
            return 0
        fi
        if ((attempt < attempts)); then
            sleep 1
        fi
    done
    return 1
}

print_space_ok() {
    step "кладовщик на связи: свободно ${SPACE_FREE_GB} ГБ из ${SPACE_TOTAL_GB} ГБ"
}

# Пользователь, папка данных и папка бинарников на хранилище.
# Повторный запуск безопасен; существующие /mnt/storage и /mnt/storage/qubite не меняем,
# только даём qubite-drive право прохода к папке данных (ACL: u:qubite-drive:--x).
# Папка данных нужна до restart: служба пишет только в неё (ReadWritePaths в юните).
prepare_storage() {
    local mounted=""
    if ! mounted="$(remote 'if mountpoint -q /mnt/storage; then echo yes; else echo no; fi' 2>/dev/null)"; then
        die "нет связи с хранилищем"
    fi
    if [[ $mounted != yes ]]; then
        die "диск /mnt/storage не смонтирован"
    fi
    if ! remote 'command -v setfacl >/dev/null 2>&1 || { echo "на хранилище нет setfacl (пакет acl)" >&2; exit 1; }
id qubite-drive >/dev/null 2>&1 || useradd --system --user-group --home-dir /var/lib/qubite-drive --shell /usr/sbin/nologin qubite-drive
[ -d /mnt/storage ] || install -d -m 755 -o root -g root /mnt/storage
[ -d /mnt/storage/qubite ] || install -d -m 755 -o root -g root /mnt/storage/qubite
install -d -m 750 -o qubite-drive -g qubite-drive /mnt/storage/qubite/drive
setfacl -m u:qubite-drive:--x /mnt/storage /mnt/storage/qubite
install -d -m 755 /opt/qubite-drive/bin
runuser -u qubite-drive -- test -x /mnt/storage/qubite/drive
runuser -u qubite-drive -- test -w /mnt/storage/qubite/drive'; then
        die "не смог подготовить пользователя и папки на хранилище (нужны root и setfacl из пакета acl)"
    fi
}

remote_sha() {
    remote 'if [ -f /opt/qubite-drive/bin/qubite ]; then sha256sum /opt/qubite-drive/bin/qubite | cut -d" " -f1; fi' 2>/dev/null || true
}

remote_failed_sha() {
    remote 'if [ -f /opt/qubite-drive/bin/qubite.failed ]; then sha256sum /opt/qubite-drive/bin/qubite.failed | cut -d" " -f1; fi' 2>/dev/null || true
}

# Одним входом ssh: sha текущего, sha прошлого и состояние службы (по строке).
remote_status() {
    remote 'if [ -f /opt/qubite-drive/bin/qubite ]; then sha256sum /opt/qubite-drive/bin/qubite | cut -d" " -f1; else echo нет; fi
if [ -f /opt/qubite-drive/bin/qubite.prev ]; then sha256sum /opt/qubite-drive/bin/qubite.prev | cut -d" " -f1; else echo нет; fi
systemctl is-active qubite-storage-agent.service 2>/dev/null || true' 2>/dev/null
}

# Замок от одновременных запусков: таймер и ручной запуск не должны переставлять бинарники
# вдвоём. $1 — timer (занято — тихо выйти) или manual (сказать «уже идёт установка»).
take_lock() {
    local mode="$1"
    exec 9>"$LOCK_FILE"
    if flock -n 9; then
        return 0
    fi
    if [[ $mode == timer ]]; then
        exit 0
    fi
    die "уже идёт установка (занят $LOCK_FILE)"
}

local_version() {
    local out=""
    if out="$("$LOCAL_BIN" version 2>/dev/null | head -1)"; then
        printf '%s\n' "$out"
    fi
}

copy_binary() {
    if ! remote 'cat > /opt/qubite-drive/bin/qubite.new && chmod 755 /opt/qubite-drive/bin/qubite.new' <"$LOCAL_BIN"; then
        remote 'rm -f /opt/qubite-drive/bin/qubite.new' >/dev/null 2>&1 || true
        die "не скопировал бинарник на хранилище"
    fi
}

# Новый бинарник должен запускаться на хранилище, печатать `qubite <версия>` и знать
# подкоманду storage-agent. Не прошёл — остаётся как qubite.failed, чтобы таймер не повторял.
check_new_binary() {
    local out=""
    local why="новый бинарник на хранилище не запускается"
    if out="$(remote '/opt/qubite-drive/bin/qubite.new version' 2>/dev/null)" \
        && [[ $out == qubite\ * && -n ${out#qubite } ]]; then
        if remote '/opt/qubite-drive/bin/qubite.new storage-agent --help >/dev/null 2>&1'; then
            return 0
        fi
        why="в бинарнике нет storage-agent"
    fi
    remote 'mv -f /opt/qubite-drive/bin/qubite.new /opt/qubite-drive/bin/qubite.failed' >/dev/null 2>&1 || true
    die "$why — оставил текущий"
}

switch_to_new() {
    remote 'if [ -f /opt/qubite-drive/bin/qubite ]; then mv -f /opt/qubite-drive/bin/qubite /opt/qubite-drive/bin/qubite.prev || exit 1; fi
mv -f /opt/qubite-drive/bin/qubite.new /opt/qubite-drive/bin/qubite' || die "не смог переключить бинарник на хранилище"
}

restart_agent() {
    remote 'systemctl restart qubite-storage-agent.service'
}

# Состояние прошлого бинарника: 0 — есть, 1 — файла нет, 2 — ssh не сработал.
remote_prev_state() {
    local rc=0
    remote 'test -f /opt/qubite-drive/bin/qubite.prev' 2>/dev/null || rc=$?
    if ((rc == 0)); then
        return 0
    fi
    if ((rc == 1)); then
        return 1
    fi
    return 2
}

# Вернуть прошлый бинарник, не удаляя новый: он остаётся рядом как qubite.failed.
restore_prev() {
    remote 'mv -f /opt/qubite-drive/bin/qubite /opt/qubite-drive/bin/qubite.failed && mv -f /opt/qubite-drive/bin/qubite.prev /opt/qubite-drive/bin/qubite'
}

# Поменять текущий и прошлый бинарники местами через временное имя, ничего не удаляя.
swap_binaries() {
    remote 'mv -f /opt/qubite-drive/bin/qubite /opt/qubite-drive/bin/qubite.swap && mv -f /opt/qubite-drive/bin/qubite.prev /opt/qubite-drive/bin/qubite && mv -f /opt/qubite-drive/bin/qubite.swap /opt/qubite-drive/bin/qubite.prev'
}

remote_service_state() {
    local state=""
    state="$(remote 'systemctl is-active qubite-storage-agent.service' 2>/dev/null)" || true
    printf '%s\n' "${state:-нет связи}"
}

# Установка и обновление. $1 — timer (--if-changed) или manual. Если на хранилище уже тот же
# бинарник — не копируем; лежащую службу перезапускаем, живую не трогаем. Таймер не повторяет
# бинарник, который уже лежал в qubite.failed; ручной запуск повторяет.
do_install() {
    local mode="$1"
    [[ $EUID -eq 0 ]] || die "запускать от root (sudo)"
    need_cmds ssh curl sha256sum jq flock
    take_lock "$mode"
    [[ -x $LOCAL_BIN ]] || die "нет бинарника $LOCAL_BIN"
    need_env
    prepare_storage

    local local_sha remote_sha local_ver failed_sha
    local_sha="$(sha256sum "$LOCAL_BIN" | awk '{print $1}')"
    remote_sha="$(remote_sha)"
    if [[ -n $remote_sha && $local_sha == "$remote_sha" ]]; then
        step "на хранилище уже стоит этот бинарник"
        if wait_space "$SPACE_WAIT_SECS"; then
            print_space_ok
            return 0
        fi
        # Бинарник тот же, но служба могла остаться в failed после ошибки настроек:
        # перезапускаем только лежащую, живую не трогаем (например, при упавшем туннеле).
        local service_state
        service_state="$(remote_service_state)"
        if [[ $service_state == failed || $service_state == inactive ]] \
            && restart_agent && wait_space "$SPACE_WAIT_SECS"; then
            step "кладовщик перезапущен"
            print_space_ok
            return 0
        fi
        step "кладовщик не отвечает"
        return 1
    fi

    if [[ $mode == timer ]]; then
        failed_sha="$(remote_failed_sha)"
        if [[ -n $failed_sha && $local_sha == "$failed_sha" ]]; then
            step "этот бинарник уже не прошёл проверку — жду новый"
            return 0
        fi
    fi

    local_ver="$(local_version)"
    [[ -n $local_ver ]] || die "локальный бинарник $LOCAL_BIN не запускается"
    step "ставлю бинарник на хранилище ($local_ver)"
    copy_binary
    check_new_binary
    switch_to_new

    if restart_agent; then
        step "кладовщик перезапущен"
        if wait_space "$SPACE_WAIT_SECS"; then
            print_space_ok
            return 0
        fi
    fi

    step "новый кладовщик не ответил"
    local prev_rc=0
    remote_prev_state || prev_rc=$?
    if ((prev_rc == 2)); then
        step "нет связи с хранилищем — откат не сделать"
        return 1
    fi
    if ((prev_rc == 1)); then
        remote 'mv -f /opt/qubite-drive/bin/qubite /opt/qubite-drive/bin/qubite.failed' \
            || step "не смог отложить плохой бинарник как qubite.failed"
        step "прошлого бинарника нет, вернуть нечего"
        return 1
    fi
    restore_prev || die "не смог вернуть прошлый бинарник на хранилище"
    restart_agent || true
    step "вернул прошлый бинарник"
    if wait_space "$SPACE_WAIT_SECS"; then
        step "прошлый кладовщик на связи: свободно ${SPACE_FREE_GB} ГБ из ${SPACE_TOTAL_GB} ГБ"
    else
        step "прошлый кладовщик тоже не отвечает"
    fi
    return 1
}

do_check() {
    need_cmds curl jq
    need_env
    SPACE_CURL_TIMEOUT=3
    if wait_space "$SPACE_CHECK_TRIES"; then
        print_space_ok
        return 0
    fi
    step "кладовщик не отвечает"
    return 1
}

do_rollback() {
    [[ $EUID -eq 0 ]] || die "запускать от root (sudo)"
    need_cmds ssh curl jq flock
    take_lock manual
    need_env
    local prev_rc=0
    remote_prev_state || prev_rc=$?
    if ((prev_rc == 2)); then
        step "нет связи с хранилищем"
        return 1
    fi
    if ((prev_rc == 1)); then
        step "прошлого бинарника нет"
        return 1
    fi
    swap_binaries || die "не смог поменять бинарники на хранилище"
    if restart_agent; then
        if wait_space "$SPACE_WAIT_SECS"; then
            step "вернул прошлый бинарник"
            print_space_ok
            return 0
        fi
    fi
    swap_binaries || die "не смог вернуть бинарники на место"
    restart_agent || true
    step "прошлый кладовщик не ответил, вернул обратно"
    return 1
}

do_status() {
    need_cmds ssh curl sha256sum jq
    load_env

    local local_sha="" ver="" cur="" prev="" service="" space_line="не отвечает"
    local out=""
    local -a rows=()
    if [[ -f $LOCAL_BIN ]]; then
        local_sha="$(sha256sum "$LOCAL_BIN" 2>/dev/null | awk '{print $1}')" || true
        ver="$(local_version)"
        if [[ -n $local_sha ]]; then local_sha="${local_sha:0:12}"; else local_sha="нет"; fi
        echo "локальный: $LOCAL_BIN  sha256 $local_sha  версия ${ver:-не запускается}"
    else
        echo "локальный: $LOCAL_BIN нет файла"
    fi
    service="нет связи"
    if out="$(remote_status)"; then
        mapfile -t rows <<<"$out"
        cur="${rows[0]:-нет}"
        prev="${rows[1]:-нет}"
        service="${rows[2]:-нет}"
    else
        cur="нет"
        prev="нет"
    fi
    if [[ -n $cur && $cur != нет ]]; then cur="${cur:0:12}"; fi
    if [[ -n $prev && $prev != нет ]]; then prev="${prev:0:12}"; fi
    echo "хранилище: текущий $cur  прошлый $prev  служба $service"

    SPACE_CURL_TIMEOUT=3
    if ((${#SECRET} >= 32)) && space_answer; then
        space_line="свободно ${SPACE_FREE_GB} ГБ из ${SPACE_TOTAL_GB} ГБ"
    fi
    echo "space: $space_line"
}

if [[ $# -gt 1 ]]; then
    die "непонятный ключ: $2"
fi
case "${1:-}" in
    "") do_install manual ;;
    --if-changed) do_install timer ;;
    --check) do_check ;;
    --rollback) do_rollback ;;
    --status) do_status ;;
    *) die "непонятный ключ: $1 (есть --if-changed, --check, --rollback, --status)" ;;
esac
