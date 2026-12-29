# Клиенты: web, desktop, Android

Решения владельца: web — React + TypeScript, desktop — Tauri, Android — Kotlin для Ink и тяжёлых частей, остальное — общий интерфейс ([D-003](../product/DECISIONS.md)).

## 1. Один интерфейс — три оболочки

```mermaid
flowchart TB
    UI["apps/web — React + TS<br/>packages/ui, motion, companions"]
    UI --> BROWSER["Браузер / PWA<br/>офлайн: IndexedDB → позже SQLite WASM"]
    UI --> TAURI["Desktop: Tauri 2<br/>qubite-local (Rust) напрямую"]
    UI --> ANDROID["Android: оболочка на Kotlin<br/>с WebView, apps/android"]
    ANDROID --> INK["Нативное «Рисование»<br/>Kotlin + Compose + Jetpack Ink"]
```

- **Один дизайн везде**: компоненты, токены, анимации и помощники живут в `packages/`. Нативно делаем только то, где нужна системная скорость (перо) или системные API (Share, уведомления, фоновые задачи).
- **Адаптивность, а не растяжение**: телефон — быстрый ввод, задачи, Command; планшет — Ink и документы; ПК — панели, несколько документов.

## 2. Web / PWA

**Firefox — главный браузер владельца** ([D-114](../product/DECISIONS.md)): всё обязано работать в Firefox на ПК и Android. Никаких функций «только для Chrome»; e2e-тесты обязательно гоняются в Firefox.


- Vite, TanStack Router (маршруты по модулям и поддоменам), TanStack Query (кэш API).
- Сгенерированный клиент API из OpenAPI (`packages/api-client`).
- Офлайн в MVP: очередь операций в IndexedDB (обязательно для Command/Inbox), Service Worker для оболочки. Полная локальная БД в браузере — позже (OPEN, задача FND-005).

## 3. Desktop (Tauri 2)

- Первая платформа — **Linux** (владелец на CachyOS), затем Windows/macOS.
- `qubite-local` подключается как Rust-зависимость Tauri: SQLite, синхронизация, поиск.
- Глобальная горячая клавиша Command, системный трей, уведомления.
- Вход: системный браузер → Qubite Auth → PKCE → deep link `qubite://auth/callback` (или `http://127.0.0.1:<порт>/callback`). Сервер готов (AUTH-006, [D-177](../product/DECISIONS.md)): клиент `qubite-desktop`, токены — в защищённом хранилище ОС (Secret Service / keyring).

## 4. Android

- **Оболочка — своя на Kotlin с WebView** ([ADR 0010](decisions/0010-android-kotlin-shell.md)), код — `apps/android`. Внутри тот же сайт; мост — `window.QubiteAndroid`.
- **«Рисование» — нативное** (Compose + Jetpack Ink): тетради, черновик без краёв, письмо поверх PDF, стабилизация, ровные фигуры, лассо, вопрос агенту по обведённому. Хранится на устройстве, копия уходит на сервер ([INK_FORMAT](../engineering/INK_FORMAT.md)).
- **Сборка — только GitHub Actions** (`android.yml`): тесты, подписанный APK, прогон на эмуляторе планшета со снимками. Из `main` выходит релиз `android-v0.2.N`; приложение само говорит о новой версии. Ключ подписи — в секретах репозитория и у владельца на сервере: потеряется — обновления поверх старой версии не встанут.
- **Напоминания без сервисов Google** (D-1177): планшет берёт их на двое суток вперёд (`GET /api/v1/notifications/upcoming`) и ставит свои будильники, колокольчик проверяет раз в 15 минут. Код — `shell/Notices.kt`.
- **Значки разделов и виджет «Мысль»** ([D-125](../product/DECISIONS.md)): раздел отдельным значком открывает то же приложение сразу на нём. Мысль без сети ждёт в `shell/Outbox.kt`.
- **Уведомления планшета во «Входящие»** ([D-124](../product/DECISIONS.md), D-1179): только из приложений, которые человек отметил сам. Код — `shell/PhoneInbox.kt`. Служба есть лишь в **полной сборке** (`-Pnotices`, `src/notices/AndroidManifest.xml`, файл `…-full.apk`): обычный APK с ней Play Защита не даёт поставить из браузера (D-1223). Полную ставит само приложение (`Updates.complete`).
- **«Для разработки»** (D-1225): `dev/` — запись щипков. Файлы `{"kind":"gestures"}` лежат в служебной тетради «Жесты для разработки»; кадр — `[мс, вид, палец, id, x, y, пятно, нажим, чем, …]`, всё в dp.
- **Сайт без сети** (D-1178): `sw.js?offline` держит копию сборки, данные разделов и так лежат в IndexedDB.
- **Движение и жесты** (D-1176): окна, панели и известия — `ui/Windows.kt` и `ui/Motion.kt`, пружины те же, что в `packages/motion`. Новое окно класть в `Keep`, иначе оно не уйдёт, а пропадёт.
- Дальше (APP-003): «Поделиться → Qubite».
- Эталон производительности — Redmi 12.
- Планшет владельца — Lenovo Xiaoxin Pad 2025, 11″, стилус Lenovo Stylus Pen ([D-130](../product/DECISIONS.md)). Нажим и задержку проверяет владелец на устройстве.

## 5. Общие требования к клиентам

- Офлайн-захват и честные статусы синхронизации ([SYNC_AND_HISTORY](SYNC_AND_HISTORY.md)).
- Настройки ощущений (податливость, длительность, облегчённый режим, reduced motion) — синхронизируются.
- Секреты — в системном хранилище ключей.
- Тесты: Playwright для web, проверка сборки Tauri в CI, Android-тесты и ручная проверка на устройстве владельца.
