# Банк идей

Сюда попадают идеи, которые **ещё не одобрены** для разработки. Это не план и не обещание. Владелец: «больше половины — кал, потом буду выбирать». Когда идею выбирают, она переходит в [REQUIREMENTS](REQUIREMENTS.md) или эпик в [ROADMAP](../plan/ROADMAP.md) с решением в [DECISIONS](DECISIONS.md), а здесь получает пометку.

**Статусы:** `new` — записана; `marked` — владелец отметил на скриншотах (сигнал интереса, ещё не решение); `covered` — уже есть в требованиях/плане; `accepted` — взята в план; `rejected` — отказались (с причиной).

**Расшифровка скриншотов** — [SCREENSHOTS.md](../context/ideas-2026-10-17/SCREENSHOTS.md). **Исходный текст всех идей дословно** (около 250 пунктов: заметка «Кубит 2.0», Desktop for Android, Browser, 100 + 100 идей ChatGPT, Liquid Compute, системные инструменты, скриншоты): [context/ideas-2026-10-17/RAW.md](../context/ideas-2026-10-17/RAW.md).

## 1. Идеи из разговора

| ID | Идея | Статус |
|---|---|---|
| IDEA-001 | Свои серверы и устройства в Qubite, распределение нагрузки между ними (развитие — Liquid Compute, IDEA-030) | new |
| IDEA-002 | Агент выполняет работу на другом устройстве (например, открывает Photoshop на ПК через MCP, если тот онлайн) | new |
| IDEA-003 | Агенты общаются друг с другом и с Shade AI: передают замеченное и задачи | new |
| IDEA-004 | Ярлыки модулей как у VK | accepted → [D-125](DECISIONS.md) |
| IDEA-090 | Мониторинг домашнего сервера в Qubite: доступность сервисов с уведомлением о сбое, графики CPU/памяти/температуры по машинам (как Uptime Kuma + Beszel), логи контейнеров (как Dozzle) — [D-689](DECISIONS.md) | new |
| IDEA-091 | Автоматизации в Qubite по расписанию и событиям (как n8n): вечерний отчёт по домашней сети и заблокированной рекламе из API AdGuard | new |
| IDEA-092 | Подборка новостей: раз в час RSS → локальная LLM отбирает интересное → уведомление | new |
| IDEA-093 | «Скачай видео по ссылке»: отправил ссылку боту или в Qubite — файл сохраняется в медиатеку | new |
| IDEA-094 | Локальная LLM владельца (API формата OpenAI) как помощник Qubite и субагент менеджера | new |
| IDEA-095 | Медиа, фото и Git в Qubite вместо отдельных Jellyfin/Immich/Forgejo — или как модули-обёртки над ними | new |
| IDEA-096 | **Своя сеть устройств вместо Tailscale и Cloudflare**: все устройства владельца в одной частной сети (как NetBird/Tailscale), свой DNS, свои туннели наружу (как Cloudflare Tunnel, через свой VPS с белым IP), доступ к любому устройству с любого. Основа для IDEA-001, IDEA-020, IDEA-032 (удалённый рабочий стол как AnyDesk — пример RustDesk). Лицензии: NetBird-сервер и RustDesk — AGPL-3.0 (код брать можно, но тогда Qubite тоже AGPL), клиент NetBird и Headscale — BSD-3, boringtun (WireGuard на Rust) — BSD-3, rathole/frp (туннели) — Apache-2.0 | new |
| IDEA-097 | **Агентная ОС и «Пульт» в Qubite** (по ARMS Jay E): агенты работают без ПК владельца, сами учатся на правках, тихие задачи с потолками, Recos; пульт с телефона — [AGENTIC_OS.md](../architecture/AGENTIC_OS.md), D-930…D-937, HAR-002 | accepted |
| IDEA-098 | **Удалённое управление агентами из «Пульта».** Claude Code, Codex и другие агенты работают на сервере владельца в своих штатных средах. С ПК и телефона через Qubite можно запустить задачу, открыть ту же живую сессию, ответить на вопрос или подтвердить действие, посмотреть логи, файлы и Git diff, остановить работу. Сессии живут при закрытии клиента. Агенты могут передавать друг другу задачи и результаты, а владелец — настраивать интерфейс, навыки и расширения. Образцы — Herdr, Paseo, Orca, Clay. Развитие IDEA-003 и IDEA-097, HAR-002 | new |
| IDEA-099 | **Личный зашифрованный DNS.** Резолвер на своём сервере, персональные DoH-адреса с отзываемым токеном для совместимых клиентов, отдельное имя DoT для системного «Частного DNS» Android. Доступ ограничен, открытой рекурсии нет. В подписке Qubite VPN можно задать использование этого DNS через туннель, вне профиля устройства сохраняют обычные настройки. Проверить доступность, утечки DNS и совместимость с Android и другими VPN. Развитие IDEA-096 | new |
| IDEA-100 | **Попробовать [Blood](https://github.com/anomalyco/blood) на небольшой утилите для Qubite.** Интересно, упростят ли явные зависимости функций и встроенные тесты работу с ИИ-агентами. Для пробы написать на Blood и Rust две версии утилиты, которая извлекает заголовки из Markdown. На одних и тех же файлах сравнить точность, скорость и расход памяти, затем дать агенту одинаковую задачу на доработку и сравнить число попыток до прохождения тестов. Основной стек Qubite пока оставить без изменений. | new |

## 2. Новые продуктовые направления (заметка «Кубит 2.0» + подборки)

Каждое — потенциально отдельный модуль или продукт экосистемы. Обоснование названия по [D-117](DECISIONS.md) — при принятии.

| ID | Направление | Суть | Связь с планом | Статус |
|---|---|---|---|---|
| IDEA-010 | Здоровье | Модуль здоровья | — | new |
| IDEA-011 | Отслеживание олимпиад | Календарь и трекинг олимпиад, подготовка | EPIC-LEARN, турниры | new |
| IDEA-012 | Редактор кода | Свой редактор кода; Olympiad Judge, Code Visualizer, Algorithm Playground | — | new |
| IDEA-013 | **Qubite Desktop** (Linux) | Аналог GNOME/KDE, тайлинг, сервисы Qubite встроены | Расширяет Tauri-клиент | new |
| IDEA-014 | **Qubite OS** | Дистрибутив на базе CachyOS + Qubite Desktop: умный курсор, магазин приложений, AI-функции, лёгкий переход с Windows, свобода интерфейса и выбора стиля, лёгкий установщик и live-система | — | new |
| IDEA-015 | Qubite CAD | Параметрический CAD, web и desktop. Модуль для Android-планшета после Пульта | [CAD-001](https://github.com/kirillkuz1122/qubite/issues/386), [D-1262](decisions/114.md) | accepted |
| IDEA-016 | Qubite Art | На основе идей ArtCraft, но связан с экосистемой: свой минималистичный интерфейс, есть web-версия | EPIC-STUDIO | new |
| IDEA-017 | Qubite Password | Свой менеджер паролей (passkeys, TOTP, автозаполнение; AI не видит хранилище) | EPIC-VAULT | new |
| IDEA-018 | **Qubite Browser** | Браузер с 20 функциями: Site Remix, Feature Injection, Teach by Doing, Agent Tabs, Knowledge Capture, Project Sessions и др. (RAW §4) | Расширение Writer/Search | new |
| IDEA-019 | AI-детектор и «очеловечивание» | Проверка текста на AI и оригинальность + переписывание | EPIC-WRITER | new |
| IDEA-020 | **Qubite Cloud + Airdrop (Nearby)** | Своё облако + обмен файлами между устройствами рядом, как AirDrop: автопоиск устройств, без центрального сервера, временные общие пространства | Файлы ядра, Device Bridge | marked |
| IDEA-021 | Qubite Music | Музыка | — | new |
| IDEA-022 | Qubite Films | Фильмы | — | new |
| IDEA-023 | Qubite Помощник (как Алиса / Джарвис) | Голосовой ассистент | EPIC-AGENTS, Dragon (IDEA-047) | new |
| IDEA-024 | Qubite VirusTotal / Sandbox | Проверка файлов, изоляция подозрительных программ | — | new |
| IDEA-025 | Qubite Home | Home Assistant + Shade AI | accepted → [QUBITE_HOME](QUBITE_HOME.md) |
| IDEA-026 | **Qubite Desktop for Android** | Лаунчер: AI Desktop Remix, Adaptive Workspace, Smart Launcher (= Command), Live Widgets Studio, рабочие пространства, Stylus Desktop, Continuity Android↔Linux, расширения (RAW §3) | CLI, HOME-04, SYNC-06 | new |
| IDEA-027 | **Qubite Trace (факт-чекинг)** | Проверка фактов и происхождения информации: первоисточники, даты, противоречия, цепочка распространения. Владелец видит это как функцию, а не отдельный продукт | EPIC-SEARCH, KNOW | marked |
| IDEA-028 | Qubite Manufacture | От 3D-модели к изделию: пригодность, материал, способ производства, документация, 3D-принтеры/CNC | IDEA-015 | new |
| IDEA-029 | **Qubite Access** | Адаптация устройства под человека: голос, взгляд, крупные элементы; общие настройки доступности между приложениями | UX-06 | marked |
| IDEA-030 | Liquid Compute | Все устройства как один компьютер, распределённые задачи с контрольными точками; первый эксперимент — очередь задач на 2–3 устройства | IDEA-001 | new |
| IDEA-031 | Системные инструменты Linux | Doctor, Bridge (планшет как монитор/графпланшет), Devices, Energy, Port, Firewall, Input, Display, Driver Hub, Thermal, Containers, NetScope, Universal Clipboard, Permissions, Matter, Twin, Format (RAW §7) | IDEA-013/014 | new |
| IDEA-032 | **Удалённый доступ** (как TeamViewer/AnyDesk) | Открыл, получил код, подключился, без регистрации и настройки серверов | — | marked |
| IDEA-033 | **AppBridge (как iPhone Mirroring)** | Не эмулятор: телефон лежит рядом, а с ПК управляешь его приложениями в отдельных окнах; уведомления, буфер обмена и файлы — на ПК. Как iPhone Mirroring у Apple. Связано с Qubite OS (IDEA-014) | IDEA-020, IDEA-014 | marked |
| IDEA-034 | **FileMorph** | Универсальный конвертер (FFmpeg, Pandoc, LibreOffice под красивой оболочкой), пакетно, с предпросмотром и проверкой потерь (Qubite Format) | — | marked |
| IDEA-035 | Qubite Audio | Конструктор звуковых инструментов, «не просто аудиоредактор» (со скриншота, не обведено) | — | new |

## 3. Эталоны: на какие продукты опираемся

Часть отметок владельца — не новые идеи, а **эталоны**: готовые продукты, по которым мы равняемся при доработке своих модулей ([D-128](DECISIONS.md)). При проектировании модуля агент изучает эталон и предлагает, что взять.

| Модуль Qubite | Эталон | Что берём |
|---|---|---|
| **Qubite Command** | Raycast, TextExpander | Быстрые команды, расширения, шаблоны текста с переменными, автоматизация |
| **Planner** | Sunsama, Akiflow | Дневное планирование: задачи + календарь + таймблокинг + фокус в одном экране |
| **Finance** | YNAB, Quicken | Красивый личный бюджет, удобный мобильный ввод, импорт выписок, прогноз платежей и долгов |
| **Writer** | Grammarly | Улучшить существующую проверку текста (LanguageTool): стиль, объяснения, расширение, свои LLM |
| **Турниры / Learn** | Quizlet | Переработать турниры: карточки, тесты, интервальное повторение |
| **Reader** (новый модуль) | Readwise Reader | **Владелец хочет реализовать**: библиотека книг, статей, PDF, видео; выделения → карточки повторения |

Отмечены как **идеи** (без пояснений — разобрать позже): FileMorph (IDEA-034), удалённый доступ как TeamViewer/AnyDesk (IDEA-032), Dragon Professional — диктовка и голосовое управление ПК, Subscription Exit Assistant.

## 4. Уже покрыто требованиями или планом

Многие идеи совпадают с тем, что уже записано. При выборе они не создают новых модулей, а уточняют существующие:

| Идеи (RAW) | Уже есть |
|---|---|
| Qubite Cards, Exam Simulator, Oral Examiner, Mistake Atlas, Adaptive Practice, Socratic Tutor, Exam Forecast, Skill DNA, Explain-Back | LEARN-03…LEARN-06 (Skill Tree, Mistake Library, AI Oral Exam…) |
| Ink Studio, Smart Math Ink, Diagram Ink, Ink Search, Lecture Replay, Print Composer, Infinite Canvas | INK-*, LEARN-04/05, I-25, I-32 |
| Smart Tasks, Smart Calendar, Time Blocking, Next Action, Decision Journal, Deadline Simulator | PLAN-01…PLAN-10 |
| Focus Mode, Resume Engine, Interruptions Inbox | LIFE-04, SYNC-06, Inbox (CMD) |
| Multi-Model Chat, Model Router, AI Budget Manager, Agent Permissions, Agent Timeline | AI-*, AGT-*, ACC-05 |
| Context Passport, Work Capsules | EXT-04 (Context Capsules) |
| Flow Builder, Context Triggers, Automation Sandbox, Notification Router | EXT-01/02 (Pulse), HOME-05 |
| Android Share Actions, Universal Capture | CMD-08, CMD-02 |
| Time Machine, Encrypted Sync, Migration Center | SYNC-05, LIFE-01, PLT-11 |
| Semantic Explorer, Source Chat, Answer Verifier | KNOW-02/03, Search |
| Backup Fire Drill | OPS-02 (тестовое восстановление) |
| Agent Contract, Proof of Work, Autonomous QA, Agent Pre-Mortem | Частично — правила работы агента ([AGENT_WORKFLOW](../engineering/AGENT_WORKFLOW.md)) |

### Plugin Studio — свои модули внутри Qubite

Мысль владельца от 02.01.2027 к [Plugin Studio (I-42)](../context/QUBITE_MASTER_CONTEXT.md#L536), [EXT-03, EXT-05 и EXT-06](REQUIREMENTS.md#14-pulse-расширения-mcp). Для обсуждения, без изменения очереди.

Человек описывает, как устроена его работа. Через [MCP Qubite](../architecture/PLUGINS_AND_MCP.md) он может попросить Claude или Codex создать и проверить модуль под себя или свою компанию. Пользователь сам выбирает внешний вид, расположение элементов и порядок действий. После одобрения модуля его команды автоматически становятся доступны встроенному помощнику, а данные связываются с другими разделами в пределах выданных прав.

Например, мебельная мастерская собирает свою CRM. В карточке заказа рядом лежат эскиз из «Рисования», модель из Qubite CAD, смета на «Диске» и задачи на производство. Когда клиент просит изменить ширину шкафа, помощник находит связанные материалы, пересчитывает смету и предлагает поправить сроки. Пользователю не приходится заново объяснять историю заказа.

Со временем помощник может замечать повторяющуюся работу и предлагать создать или доработать модуль. Так у каждого складывается своя рабочая среда с общей памятью и привычным оформлением.

## 5. Остальное

Все прочие идеи (данные без хаоса, инструменты программиста, домашний сервер, фриланс, физический мир, эксперименты) — в [RAW.md](../context/ideas-2026-10-17/RAW.md) по разделам. Статус всех — `new`. Разбирать их будем по запросу владельца, по одному разделу за раз.
