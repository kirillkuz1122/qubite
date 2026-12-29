# «Диск»: службы и установка

Как поставить «Диск» на основной сервер и сервер-хранилище, обновить, откатить и проверить.
Команды на основном сервере — из корня репозитория, от root (ниже `sudo`, если вы вошли владельцем).
На хранилище заходят с основного сервера: `sudo ssh storage` (у root должен работать `ssh storage`).
Повторный запуск установки безопасен; скрипт ничего чужого не удаляет, backups и git на хранилище
не трогает, секрет не печатает.

## Что где

| Что | Основной сервер | Сервер-хранилище (`ssh storage`) |
|---|---|---|
| Бинарник | `/opt/qubite/current/bin/qubite` (ссылка `current` меняется при каждом обновлении) | `/opt/qubite-drive/bin/qubite` — текущий, `/opt/qubite-drive/bin/qubite.prev` — прошлый, `/opt/qubite-drive/bin/qubite.failed` — не прошёл проверку (таймер его не повторяет) |
| Службы | `qubite-serve`, `qubite-drive-media`, `qubite-drive-tunnel`; таймеры `qubite-update.timer`, `qubite-drive-sync.timer` | `qubite-storage-agent` |
| Настройки | `/etc/qubite/pi.env` — переменные «Диска», `/etc/qubite/qubite.env` — секреты владельца | `/etc/qubite-drive/agent.env` (`root:root`, 0600) |
| Файлы «Диска» | кэш маленьких картинок `/var/lib/qubite/drive/cache` (до 4 ГБ) | `/mnt/storage/qubite/drive` (`qubite-drive:qubite-drive`, 0750) |
| Туннель | служба от `qubite`; ключ и настройки — `/etc/qubite/drive-tunnel/` (`id_ed25519`, `known_hosts`, `ssh_config`); слушает `127.0.0.1:18089` | пользователь `drive-tunnel`; ключ — `/var/lib/drive-tunnel/.ssh/authorized_keys`; кладовщик слушает `127.0.0.1:9290` |
| Установка и обновление | `/opt/qubite/bin/qubite-drive-install` (копия `deploy/drive/install-storage.sh`, 0755); таймер `qubite-drive-sync.timer` раз в 5 минут | юнит `deploy/drive/qubite-storage-agent.service` → `/etc/systemd/system/` |
| Логи | `journalctl -u qubite-serve -u qubite-drive-media -u qubite-drive-tunnel -u qubite-drive-sync` | `journalctl -u qubite-storage-agent` |

- `/mnt/storage` и `/mnt/storage/qubite` принадлежат `root:root`, 0750 — **не менять**: рядом лежат чужие backups/restic и git. Для прохода кладовщика к папке данных им выдано только право прохода для `qubite-drive` — ACL `u:qubite-drive:--x` (остальные права не меняются).
- Служба кладовщика пишет прямо в `/mnt/storage/qubite/drive` (`ReadWritePaths` в юните), поэтому в `/etc/qubite-drive/agent.env` пишется `QUBITE_STORAGE_ROOT=/mnt/storage/qubite/drive`.
- Наружу у хранилища открыт только SSH: кладовщик и туннель слушают только localhost.
- `qubite-drive` и `drive-tunnel` — системные пользователи без входа.
- Основной сервер: `qubite-serve` и `qubite-drive-media` работают от `qubite`, данные в `/var/lib/qubite`, база — PostgreSQL на `127.0.0.1:5432`. Байты «Диска» лежат только на хранилище, на основном — лишь кэш картинок.
- `qubite-drive-media` (`qubite drive-media`): настройки из `/etc/qubite/pi.env` (его читает systemd; самой службе файл и секреты владельца не видны, `QUBITE_DOTENV=0`), бинарник `/opt/qubite/current/bin/qubite`; низкий приоритет (`Nice=15`, `IOSchedulingClass=idle`, `CPUQuota=150%`), до 2 ГБ памяти (`MemoryMax=2G`), сеть только localhost (`IPAddressDeny=any`, `IPAddressAllow=localhost`), не в `qubite.slice`.

## Переменные в /etc/qubite/pi.env

Добавьте в конец `/etc/qubite/pi.env`:

```
QUBITE_DRIVE_STORAGE_URL=http://127.0.0.1:18089
QUBITE_DRIVE_STORAGE_SECRET=<тот же секрет, что QUBITE_STORAGE_SECRET на хранилище>
```

Необязательные (в коде есть значения по умолчанию — можно не писать):

```
QUBITE_DRIVE_QUOTA_GB=650
QUBITE_DRIVE_RESERVE_GB=150
```

- `QUBITE_DRIVE_STORAGE_URL` — адрес туннеля на этом сервере.
- `QUBITE_DRIVE_STORAGE_SECRET` — секрет из шага 1 установки, тот же, что `QUBITE_STORAGE_SECRET` в `/etc/qubite-drive/agent.env` на хранилище.
- `QUBITE_DRIVE_QUOTA_GB` — сколько ГБ может занять «Диск» (по умолчанию 650).
- `QUBITE_DRIVE_RESERVE_GB` — сколько ГБ на хранилище «Диск» никогда не занимает (по умолчанию 150).

Права файла: `640`, владелец `<владелец>:qubite` (так ставит `deploy/pi/install.sh`). Проверка:

```bash
ls -l /etc/qubite/pi.env
```

Экран: `-rw-r----- 1 <владелец> qubite ... /etc/qubite/pi.env`.

**Важно:** `/etc/qubite/pi.env` целиком пишет `deploy/pi/install.sh`. При его повторном запуске добавленные строки затрутся — допишите их заново и перезапустите службы:

```bash
sudo systemctl restart qubite-serve qubite-drive-media
```

При первой установке `qubite-drive-media` ещё не запущена — её включит шаг 5.

## Поставить с нуля

Основной сервер уже работает по `docs/engineering/DEPLOYMENT.md` §7 (`qubite-serve`, `qubite-update.timer`).
Шаги можно повторять: ничего не удаляется.

### 1. Секрет

```bash
openssl rand -hex 32
```

Экран: одна строка из 64 шестнадцатеричных знаков — общий секрет основного сервера и хранилища. Можно так же: `head -c 32 /dev/urandom | base64 | tr -d '/+='`. В git, чаты и логи не пишите; кладовщик не запустится, если секрет короче 32 знаков.

### 2. Переменные в /etc/qubite/pi.env

Допишите в конец `/etc/qubite/pi.env`:

```
QUBITE_DRIVE_STORAGE_URL=http://127.0.0.1:18089
QUBITE_DRIVE_STORAGE_SECRET=<секрет из шага 1>
```

Необязательные `QUBITE_DRIVE_QUOTA_GB` и `QUBITE_DRIVE_RESERVE_GB` — в разделе выше. Права — `640`, `<владелец>:qubite`. Перезапустите сервер:

```bash
sudo systemctl restart qubite-serve
```

Экран: команда молчит; `systemctl is-active qubite-serve` → `active`. Пока туннель не поднят (шаг 5), «Диск» будет отвечать, что хранилище недоступно — это нормально.

### 3. Ключ туннеля и доступ к хранилищу

На основном сервере проверьте, что у root работает вход на хранилище:

```bash
sudo ssh storage true
```

Экран: пусто (код 0). Узнайте адрес хранилища:

```bash
sudo ssh -G storage | awk '/^hostname /{print $2}'
```

Экран: адрес или имя хранилища; дальше вместо `<адрес хранилища>` подставляйте его.

Сделайте свой ключ туннеля (если `/etc/qubite/drive-tunnel/id_ed25519` уже есть, этот блок пропустите):

```bash
sudo install -d -m 750 -o root -g qubite /etc/qubite/drive-tunnel
sudo ssh-keygen -t ed25519 -N '' -C qubite-drive-tunnel -f /etc/qubite/drive-tunnel/id_ed25519
sudo chown qubite:qubite /etc/qubite/drive-tunnel/id_ed25519
sudo chmod 600 /etc/qubite/drive-tunnel/id_ed25519
```

Экран: `Generating public/private ed25519 key pair.` и строки `Your identification has been saved in /etc/qubite/drive-tunnel/id_ed25519` и `Your public key has been saved in /etc/qubite/drive-tunnel/id_ed25519.pub`. Публичный ключ (понадобится на хранилище):

```bash
sudo cat /etc/qubite/drive-tunnel/id_ed25519.pub
```

Экран: `ssh-ed25519 <публичный ключ> qubite-drive-tunnel`.

Сверьте отпечаток хранилища, чтобы не доверять ему слепо. На хранилище (`sudo ssh storage`):

```bash
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

Экран: `256 SHA256:<отпечаток> root@... (ED25519)`. На основном сервере:

```bash
ssh-keyscan -t ed25519 <адрес хранилища> | ssh-keygen -lf -
```

Экран: та же строка с тем же `SHA256:<отпечаток>`. Совпало — записываем ключ хоста в `known_hosts`:

```bash
sudo ssh-keyscan -t ed25519 <адрес хранилища> | sudo tee /etc/qubite/drive-tunnel/known_hosts >/dev/null
sudo chown qubite:qubite /etc/qubite/drive-tunnel/known_hosts
sudo chmod 600 /etc/qubite/drive-tunnel/known_hosts
```

Экран: последние команды молчат. Проверка: `sudo ssh-keygen -lf /etc/qubite/drive-tunnel/known_hosts` печатает тот же отпечаток.

Файл `/etc/qubite/drive-tunnel/ssh_config` (владелец `root:qubite`, `640`):

```bash
sudo tee /etc/qubite/drive-tunnel/ssh_config >/dev/null <<'CFG'
Host storage-drive
    HostName <адрес хранилища>
    Port 22
    User drive-tunnel
    IdentityFile /etc/qubite/drive-tunnel/id_ed25519
    IdentitiesOnly yes
    BatchMode yes
    StrictHostKeyChecking yes
    UserKnownHostsFile /etc/qubite/drive-tunnel/known_hosts
CFG
sudo chown root:qubite /etc/qubite/drive-tunnel/ssh_config
sudo chmod 640 /etc/qubite/drive-tunnel/ssh_config
```

Проверка прав:

```bash
sudo ls -l /etc/qubite/drive-tunnel
```

Экран: папка `drwxr-x--- root qubite`; `ssh_config` — `-rw-r----- root qubite`; `id_ed25519` и `known_hosts` — `-rw------- qubite qubite`.

### 4. На хранилище: кладовщик и вход туннеля

Зайдите на хранилище (`sudo ssh storage`) и выполните шаги там.

Пользователь кладовщика и папка «Диска» (если папок нет, их также создаст `install-storage.sh` до запуска службы):

```bash
id qubite-drive >/dev/null 2>&1 || useradd --system --user-group --home-dir /var/lib/qubite-drive --shell /usr/sbin/nologin qubite-drive
install -d -m 750 -o qubite-drive -g qubite-drive /mnt/storage/qubite/drive
setfacl -m u:qubite-drive:--x /mnt/storage /mnt/storage/qubite
```

`setfacl` нужен из пакета `acl`; без него служба не сможет пройти к папке данных через `/mnt/storage/qubite` (права этих папок не меняются, только добавляется право прохода для `qubite-drive`).

Проверка:

```bash
ls -ld /mnt/storage /mnt/storage/qubite /mnt/storage/qubite/drive
getfacl -p /mnt/storage /mnt/storage/qubite | grep '^user:qubite-drive:'
runuser -u qubite-drive -- test -x /mnt/storage/qubite/drive && echo доступ есть
```

Экран: первые две — `drwxr-x--- ... root root` (их не трогать!), третья — `drwxr-x--- ... qubite-drive qubite-drive ... /mnt/storage/qubite/drive`; затем две строки `user:qubite-drive:--x` и `доступ есть`.

Пользователь туннеля и ключ:

```bash
id drive-tunnel >/dev/null 2>&1 || useradd --system --user-group --home-dir /var/lib/drive-tunnel --shell /usr/sbin/nologin drive-tunnel
install -d -m 700 -o drive-tunnel -g drive-tunnel /var/lib/drive-tunnel /var/lib/drive-tunnel/.ssh
touch /var/lib/drive-tunnel/.ssh/authorized_keys
chown drive-tunnel:drive-tunnel /var/lib/drive-tunnel/.ssh/authorized_keys
chmod 600 /var/lib/drive-tunnel/.ssh/authorized_keys
```

Впишите в `/var/lib/drive-tunnel/.ssh/authorized_keys` одну строку (публичный ключ — из шага 3, одной строкой):

```
restrict,port-forwarding,permitopen="127.0.0.1:9290" ssh-ed25519 <публичный ключ> qubite-drive-tunnel
```

Проверка прав:

```bash
ls -ld /var/lib/drive-tunnel/.ssh /var/lib/drive-tunnel/.ssh/authorized_keys
```

Экран: папка `drwx------ ... drive-tunnel drive-tunnel`, файл `-rw------- ... drive-tunnel drive-tunnel`.

Настройки кладовщика `/etc/qubite-drive/agent.env` (`root:root`, `0600`). В `QUBITE_STORAGE_ROOT` — `/mnt/storage/qubite/drive`: служба пишет прямо в папку данных (`ReadWritePaths` юнита):

```bash
install -d -m 700 /etc/qubite-drive
cat > /etc/qubite-drive/agent.env <<'ENV'
QUBITE_STORAGE_BIND=127.0.0.1:9290
QUBITE_STORAGE_ROOT=/mnt/storage/qubite/drive
QUBITE_STORAGE_SECRET=<секрет из шага 1>
ENV
chown root:root /etc/qubite-drive/agent.env
chmod 600 /etc/qubite-drive/agent.env
```

Проверка:

```bash
ls -l /etc/qubite-drive/agent.env
grep '^QUBITE_STORAGE_ROOT=' /etc/qubite-drive/agent.env
```

Экран: `-rw------- 1 root root ... /etc/qubite-drive/agent.env` и `QUBITE_STORAGE_ROOT=/mnt/storage/qubite/drive`.

На этом шаги на хранилище закончены: юнит и его включение — в шаге 5 на основном сервере.

### 5. На основном сервере: юниты, установка, запуск

Выйдите из `ssh storage` на основной сервер. Из корня репозитория скопируйте юнит кладовщика на хранилище и включите его:

```bash
sudo ssh storage 'cat > /etc/systemd/system/qubite-storage-agent.service && chmod 644 /etc/systemd/system/qubite-storage-agent.service' < deploy/drive/qubite-storage-agent.service
sudo ssh storage 'systemctl daemon-reload && systemctl enable qubite-storage-agent.service'
```

Экран: первая команда молчит; вторая печатает `Created symlink /etc/systemd/system/multi-user.target.wants/qubite-storage-agent.service → /etc/systemd/system/qubite-storage-agent.service.` (если уже включена — молча). Пока **без запуска**: бинарника ещё нет, его положит скрипт ниже. Дальше — юниты основного сервера:

```bash
sudo install -m 644 deploy/drive/qubite-drive-tunnel.service deploy/drive/qubite-drive-media.service deploy/drive/qubite-drive-sync.service deploy/drive/qubite-drive-sync.timer /etc/systemd/system/
sudo install -m 755 deploy/drive/install-storage.sh /opt/qubite/bin/qubite-drive-install
sudo systemctl daemon-reload
sudo systemctl enable --now qubite-drive-tunnel.service
```

Экран: `Created symlink ... qubite-drive-tunnel.service`. Поднялся ли туннель:

```bash
systemctl is-active qubite-drive-tunnel
ss -ltn | grep 18089
```

Экран: `active`; строка вида `LISTEN 0 128 127.0.0.1:18089 0.0.0.0:*` — слушает только `127.0.0.1:18089`. Если не так — раздел «Если что-то не так».

Поставьте бинарник кладовщика на хранилище (скрипт от root сам ходит `ssh storage`, секрет не печатает):

```bash
sudo /opt/qubite/bin/qubite-drive-install
```

Экран:

```
==> ставлю бинарник на хранилище (<версия>)
==> кладовщик перезапущен
==> кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

Код 0. `<версия>` — строка из `qubite version`, например `qubite 0.1.0`. Повторный запуск безопасен: если бинарник уже тот же, на экране:

```
==> на хранилище уже стоит этот бинарник
==> кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

Если новый кладовщик не ответил, скрипт вернёт прошлый (`qubite.prev`, если он есть), отложит плохой как `qubite.failed` и выйдет с кодом 1 — подробности в разделе «Обновить». Если прошлого бинарника не было (первая установка), вернуть нечего: плохой тоже отложен как `qubite.failed`, а `/opt/qubite-drive/bin/qubite` нет — при следующем запуске служба не стартует, пока не поставить рабочий бинарник. Исправьте причину (туннель, секрет, настройки) и запустите скрипт вручную: таймер этот бинарник повторно не ставит.

Программы для службы медиа (скрипт их не ставит; нужны на основном сервере):

```bash
command -v vipsthumbnail vipsheader ffmpeg ffprobe pdftoppm
```

Экран: пять путей, например `/usr/bin/vipsthumbnail`, `/usr/bin/vipsheader`, `/usr/bin/ffmpeg`, `/usr/bin/ffprobe`, `/usr/bin/pdftoppm`. Если какого-то нет — `sudo apt install libvips-tools ffmpeg poppler-utils`. Без этих программ служба медиа не запустится.

Включите службу превью и таймер сверки кладовщика:

```bash
sudo systemctl enable --now qubite-drive-media.service qubite-drive-sync.timer
systemctl is-active qubite-serve qubite-drive-media qubite-drive-tunnel qubite-drive-sync.timer
```

Экран: четыре строки `active`. И проверка через туннель:

```bash
sudo /opt/qubite/bin/qubite-drive-install --check
```

Экран: `==> кладовщик на связи: свободно <N> ГБ из <M> ГБ`, код 0.

### 6. Caddy: рамка для PDF

Просмотр PDF на ПК (Zen/Firefox) идёт в `<iframe>` на `/api/.../content`, а у гостя по ссылке — на `/api/drive-link/.../content`. В `frame-src` заголовка CSP у сайта Qubite должно быть `'self'`, иначе Firefox блокирует рамку и вместо документа пустое место.

В репозитории `deploy/pi/qubite.caddy` уже с `'self'`, но **живой Caddy может отличаться** от файла в репозитории: например, домен `app.qubiteapp.online`, `connect-src` с `wss://app.qubiteapp.online`, отдельные блоки для `qubiteapp.online` и `app.qubiteapp.online`. Копировать `deploy/pi/qubite.caddy` целиком вместо живого файла нельзя — найдите все строки с политикой:

```bash
sudo grep -rn 'frame-src' /etc/caddy/
```

Экран: одна или несколько строк `/etc/caddy/...:... Content-Security-Policy ... frame-src ...` — для всех сайтов Qubite, в том числе `app.qubiteapp.online` и `qubiteapp.online`, если оба там есть. В **каждой** найденной строке в `frame-src` должно быть `'self'` (например, `frame-src 'self' https://challenges.cloudflare.com https://smartcaptcha.yandexcloud.net https://oauth.telegram.org`).

Если `'self'` нет хотя бы в одной строке — допишите его в `frame-src` именно в этом файле и строке (остальные директивы и хосты не меняйте). Затем перезагрузите Caddy:

```bash
sudo systemctl reload caddy
systemctl is-active caddy
```

Экран: `active`. Проверьте, что живой заголовок уже с `'self'` (для обоих доменов, которые отвечают):

```bash
curl -sI https://app.qubiteapp.online/api/health | grep -i '^content-security-policy:'
curl -sI https://qubiteapp.online/api/health | grep -i '^content-security-policy:'
```

Экран: строка `content-security-policy: ... frame-src 'self' ...` для каждого домена. Если в ответе `frame-src` без `'self'` — правка не в той строке или Caddy не перечитал файл, вернитесь к `sudo grep -rn 'frame-src' /etc/caddy/`.

Проверка в браузере: на ПК в Zen откройте PDF из «Диска» — документ виден в рамке, а не пустое место; затем сделайте ссылку на этот PDF в «Поделиться» и откройте её в другом окне (или приватном окне) Zen по `/d/<token>` — документ тоже виден в рамке. Под настоящей CSP этот путь проверяют тесты `pnpm --filter @qubite/web e2e:csp` в Chromium и Firefox: PDF у хозяина и гостя открывается без нарушений политики.

## Проверить

На основном сервере:

```bash
sudo /opt/qubite/bin/qubite-drive-install --check
```

Экран: `==> кладовщик на связи: свободно <N> ГБ из <M> ГБ`, код 0. Если `==> кладовщик не отвечает` — код 1, смотрите «Если что-то не так».

```bash
sudo /opt/qubite/bin/qubite-drive-install --status
```

Экран (три строки):

```
локальный: /opt/qubite/current/bin/qubite  sha256 <12 знаков>  версия <версия>
хранилище: текущий <12 знаков>  прошлый <12 знаков>  служба active
space: свободно <N> ГБ из <M> ГБ
```

Если кладовщик не отвечает или туннель лежит, в последней строке будет `space: не отвечает`. Вместо отсутствующих хэшей — `нет`, вместо ответа службы — `нет связи`.

```bash
systemctl is-active qubite-serve qubite-drive-media qubite-drive-tunnel qubite-drive-sync.timer
ss -ltn | grep 18089
sudo journalctl -u qubite-drive-tunnel -u qubite-drive-media -u qubite-drive-sync -n 50 --no-pager
```

Экран: четыре строки `active`; в `ss` — `127.0.0.1:18089` (не `0.0.0.0` и не `[::]`); в логах ошибок нет, в конце — вывод последнего запуска сверки.

На хранилище (`sudo ssh storage`):

```bash
systemctl is-active qubite-storage-agent
ss -ltn | grep 9290
ls -ld /mnt/storage/qubite/drive
journalctl -u qubite-storage-agent -n 50 --no-pager
```

Экран: `active`; строка вида `LISTEN 0 128 127.0.0.1:9290 0.0.0.0:*` — только localhost (если `0.0.0.0:9290` или `*:9290`, кладовщик слышен снаружи: проверьте `QUBITE_STORAGE_BIND=127.0.0.1:9290` в `/etc/qubite-drive/agent.env` и перезапустите службу); `drwxr-x--- ... qubite-drive qubite-drive ... /mnt/storage/qubite/drive`; в логе ошибок нет.

## Обновить

Сервер обновляется сам: `qubite-update.timer` меняет ссылку `/opt/qubite/current`. Кладовщик догоняет сервер сам: `qubite-drive-sync.timer` раз в 5 минут запускает `qubite-drive-sync.service` → `/opt/qubite/bin/qubite-drive-install --if-changed` (от root, `ssh storage`). Скрипт сравнивает sha256 `/opt/qubite/current/bin/qubite` и `/opt/qubite-drive/bin/qubite`: совпали — не копирует и не трогает работающую службу (в журнале — «на хранилище уже стоит этот бинарник» и «кладовщик на связи»; если служба на хранилище лежала — перезапустит её и проверит снова); другой — копирует его на хранилище, сохраняет прошлый как `qubite.prev`, перезапускает `qubite-storage-agent`, проверяет `space` через туннель и при неудаче возвращает прошлый (код 1). Плохой бинарник скрипт откладывает как `/opt/qubite-drive/bin/qubite.failed`, и таймер больше не ставит тот же бинарник (в журнале — «этот бинарник уже не прошёл проверку — жду новый», код 0): повторяет его только ручной запуск после исправления причины или новая сборка сервера. Таймер выбран вместо `ExecStartPost` у `qubite-serve`: недоступное хранилище не задерживает и не ломает запуск сервера.

Служба превью `/opt/qubite/current/bin/qubite` не переживает смену ссылки `current` сама: старый процесс остаётся на прежнем бинарнике. Поэтому `qubite-drive-sync.service` перед каждым запуском (строкой `ExecStartPre`) сверяет sha256 запущенного процесса `qubite-drive-media` с `/opt/qubite/current/bin/qubite` и, если они разошлись, а `qubite-serve` уже работает на новом бинарнике (миграции базы позади), перезапускает `qubite-drive-media`. Совпали — не трогает, чтобы не обрывать сборку превью. Это происходит само в течение 5 минут после обновления или отката сервера, вручную перезапускать службу превью не нужно.

Копия самого скрипта на сервере сама не обновляется: `qubite-update` обновляет только бинарник сервера и `/opt/qubite/bin/qubite-update`, а `deploy/drive` в релизный архив не входит. После правки `deploy/drive/install-storage.sh` в репозитории обновите его копию на сервере (из корня репозитория):

```bash
sudo install -m 755 deploy/drive/install-storage.sh /opt/qubite/bin/qubite-drive-install
```

Экран: команда молчит. Таймер берёт новую копию со следующего запуска; можно сразу запустить `sudo /opt/qubite/bin/qubite-drive-install --check`.

Обновить кладовщика сейчас, не дожидаясь таймера (ручной запуск ставит бинарник, даже если он уже лежал в `qubite.failed`, и проверяет снова):

```bash
sudo /opt/qubite/bin/qubite-drive-install
```

Экран при обновлении:

```
==> ставлю бинарник на хранилище (<версия>)
==> кладовщик перезапущен
==> кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

Экран, когда бинарник уже тот же:

```
==> на хранилище уже стоит этот бинарник
==> кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

Код 0. Если бинарник совпал, а служба на хранилище лежала, добавятся строки `==> кладовщик перезапущен` и `==> кладовщик на связи: свободно <N> ГБ из <M> ГБ`. Службу превью после обновления сервера перезапустит сам `qubite-drive-sync.service` при очередном запуске таймера (не дольше 5 минут): он сравнивает бинарник её процесса с `/opt/qubite/current/bin/qubite`. Проверить, что она уже на новом бинарнике:

```bash
p=$(sudo systemctl show -p MainPID --value qubite-drive-media); sudo sha256sum /proc/$p/exe /opt/qubite/current/bin/qubite
```

Экран: две одинаковые суммы sha256, первая — для `/proc/<pid>/exe`, вторая — для `/opt/qubite/current/bin/qubite`; `systemctl is-active qubite-drive-media` → `active`.

Если обновление не прошло, на экране:

```
==> ставлю бинарник на хранилище (<версия>)
==> кладовщик перезапущен
==> новый кладовщик не ответил
==> вернул прошлый бинарник
==> прошлый кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

(или `==> прошлый кладовщик тоже не отвечает`, или `==> прошлого бинарника нет, вернуть нечего`, если прошлого бинарника не было), код 1. Плохой бинарник отложен как `/opt/qubite-drive/bin/qubite.failed`, и таймер его больше не ставит. Если прошлого бинарника не было (`==> прошлого бинарника нет, вернуть нечего`), `/opt/qubite-drive/bin/qubite` теперь нет: после перезапуска служба не стартует, пока не поставить рабочий бинарник — исправьте причину и запустите `sudo /opt/qubite/bin/qubite-drive-install` вручную или дождитесь новой сборки сервера. Если ssh до хранилища оборвался посреди обновления (`==> нет связи с хранилищем — откат не сделать`), плохой бинарник остался текущим — после восстановления связи запустите скрипт вручную.

Если новый бинарник не прошёл проверку ещё до переключения, на экране `ошибка: новый бинарник на хранилище не запускается — оставил текущий` (или `ошибка: в бинарнике нет storage-agent — оставил текущий`), код 1: текущий бинарник не тронут, а плохой отложен как `qubite.failed`. Куда смотреть:

```bash
sudo journalctl -u qubite-drive-sync.service -n 50 --no-pager
sudo journalctl -u qubite-serve -n 50 --no-pager
sudo /opt/qubite/bin/qubite-update --status
sudo ssh storage journalctl -u qubite-storage-agent -n 50 --no-pager
```

## Откатить

Кладовщик на хранилище — вернуть прошлый бинарник (`qubite.prev`):

```bash
sudo /opt/qubite/bin/qubite-drive-install --rollback
```

Экран, если получилось (код 0):

```
==> вернул прошлый бинарник
==> кладовщик на связи: свободно <N> ГБ из <M> ГБ
```

Если прошлого бинарника нет (код 1):

```
==> прошлого бинарника нет
```

Если нет связи с хранилищем по ssh (код 1):

```
==> нет связи с хранилищем
```

Если прошлый не ответил, скрипт вернул текущий обратно (код 1):

```
==> прошлый кладовщик не ответил, вернул обратно
```

Сервер: `sudo /opt/qubite/bin/qubite-update --rollback` (при нужде `--with-db`). Он кладовщика не трогает: через 5 минут `qubite-drive-sync.timer` увидит, что `/opt/qubite/current/bin/qubite` отличается от бинарника на хранилище, и приведёт кладовщика к версии сервера. Можно не ждать:

```bash
sudo /opt/qubite/bin/qubite-drive-install
```

Службу превью перезапустит сам `qubite-drive-sync.service` при очередном запуске таймера (в течение 5 минут): если её процесс работает не на `/opt/qubite/current/bin/qubite`, таймер перезапустит `qubite-drive-media`.

## Если что-то не так

**Туннель не поднялся** (`systemctl is-active qubite-drive-tunnel` не `active`, `ss -ltn | grep 18089` пусто). Смотрите:

```bash
sudo systemctl --no-pager status qubite-drive-tunnel
sudo journalctl -u qubite-drive-tunnel -n 50 --no-pager
```

Частые причины: `Permission denied (publickey)` — ключ не в `/var/lib/drive-tunnel/.ssh/authorized_keys` или неверные права/владелец (`700` на папке, `600` на файле, `drive-tunnel:drive-tunnel`); `Host key verification failed` — в `/etc/qubite/drive-tunnel/known_hosts` не тот отпечаток (сверьте заново по шагу 3); `Address already in use` — порт `18089` занят; в `ssh_config` неверный `HostName`. После правки: `sudo systemctl restart qubite-drive-tunnel`.

**401 — секреты разошлись.** `QUBITE_STORAGE_SECRET` в `/etc/qubite-drive/agent.env` на хранилище и `QUBITE_DRIVE_STORAGE_SECRET` в `/etc/qubite/pi.env` на основном сервере должны быть одним и тем же секретом не короче 32 знаков. Не печатайте секрет в чат и логи. Частая причина — повторный запуск `deploy/pi/install.sh` стёр строки из `/etc/qubite/pi.env`. Поправьте оба файла и перезапустите: на основном `sudo systemctl restart qubite-serve qubite-drive-media`, на хранилище `sudo ssh storage systemctl restart qubite-storage-agent`.

**426 — версии договора разошлись.** Сервер и кладовщик из разных сборок: обновите кладовщика `sudo /opt/qubite/bin/qubite-drive-install` (или дождитесь `qubite-drive-sync.timer`), посмотрите `sudo /opt/qubite/bin/qubite-drive-install --status`. Если этот бинарник уже лежит в `qubite.failed`, таймер его не ставит — нужен ручной запуск после исправления причины или новая сборка сервера. После отката сервера — `sudo /opt/qubite/bin/qubite-drive-install --rollback` или дождитесь таймера.

**Служба `qubite-drive-media` не стартует.** Проверьте программы: `command -v vipsthumbnail vipsheader ffmpeg ffprobe pdftoppm`; если чего-то нет — `sudo apt install libvips-tools ffmpeg poppler-utils`. Лог: `sudo journalctl -u qubite-drive-media -n 50 --no-pager` — назовёт недостающую программу. Ещё причина — нет `/etc/qubite/pi.env`: его читает systemd при запуске службы (права `640`, владелец `<владелец>:qubite`, правит `deploy/pi/install.sh`); самой службе файл намеренно не виден.

**Кладовщик не стартует или папка хранилища.** На хранилище (`sudo ssh storage`):

```bash
systemctl --no-pager status qubite-storage-agent
journalctl -u qubite-storage-agent -n 50 --no-pager
ls -ld /mnt/storage /mnt/storage/qubite /mnt/storage/qubite/drive
grep '^QUBITE_STORAGE_ROOT=' /etc/qubite-drive/agent.env
```

Папка `drive` должна быть `qubite-drive:qubite-drive`, `0750`; если нет (от root на хранилище): `chown qubite-drive:qubite-drive /mnt/storage/qubite/drive && chmod 750 /mnt/storage/qubite/drive`. Права `/mnt/storage` и `/mnt/storage/qubite` не менять; для прохода к папке данных у `qubite-drive` должен быть ACL `setfacl -m u:qubite-drive:--x /mnt/storage /mnt/storage/qubite` — проверьте `getfacl -p /mnt/storage /mnt/storage/qubite | grep '^user:qubite-drive:'` и `runuser -u qubite-drive -- test -x /mnt/storage/qubite/drive`. Если диск не смонтирован, скрипт установки остановится с `ошибка: диск /mnt/storage не смонтирован`, а служба не стартует (`RequiresMountsFor=/mnt/storage`). `QUBITE_STORAGE_ROOT` в `agent.env` должен быть `/mnt/storage/qubite/drive`.

**Кладовщик не отвечает** (`--check` печатает `==> кладовщик не отвечает`, код 1). Сначала проверьте туннель (выше), потом службу на хранилище: `sudo ssh storage systemctl is-active qubite-storage-agent`, `sudo ssh storage journalctl -u qubite-storage-agent -n 50 --no-pager`, `sudo ssh storage ss -ltn | grep 9290` — должен быть `127.0.0.1:9290`.

**PDF на ПК в Zen — пустая рамка.** В `frame-src` файла Caddy, где он задан (найдите `sudo grep -rn 'frame-src' /etc/caddy/` и проверьте все найденные строки, в том числе для `app.qubiteapp.online` и `qubiteapp.online`), нет `'self'` — см. шаг 6 установки.
