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
- **Сборка — только GitHub Actions** (`android.yml`): тесты, подписанный APK, прогон на эмуляторе планшета со снимками. Из `main` выходит релиз `android-v0.1.N`; приложение само говорит о новой версии. Ключ подписи — в секретах репозитория и у владельца на сервере: потеряется — обновления поверх старой версии не встанут.
- Дальше (APP-003): уведомления, «Поделиться → Qubite», виджет. Ниже — что для этого решено.
- Share Sheet «Поделиться → Qubite», виджет быстрого ввода, уведомления.
- **Ярлыки модулей** ([D-125](../product/DECISIONS.md)): как VK Музыка у VK — отдельные иконки (Qubite Planner, Qubite Ink…) открывают основное приложение сразу в нужном модуле (Android shortcuts / дополнительные launcher-активности, на desktop — отдельные ярлыки). Модули грузятся по мере необходимости.
- **Перехват уведомлений телефона** (для Shade AI и Inbox) — в приложении Qubite, с явным разрешением и настройкой, какие приложения читать ([D-124](../product/DECISIONS.md)).
- Эталон производительности — Redmi 12.
- Планшет владельца — Lenovo Xiaoxin Pad 2025, 11″, стилус Lenovo Stylus Pen ([D-130](../product/DECISIONS.md)). Нажим и задержку проверяет владелец на устройстве.

## 5. Общие требования к клиентам

- Офлайн-захват и честные статусы синхронизации ([SYNC_AND_HISTORY](SYNC_AND_HISTORY.md)).
- Настройки ощущений (податливость, длительность, облегчённый режим, reduced motion) — синхронизируются.
- Секреты — в системном хранилище ключей.
- Тесты: Playwright для web, проверка сборки Tauri в CI, Android-тесты и ручная проверка на устройстве владельца.
