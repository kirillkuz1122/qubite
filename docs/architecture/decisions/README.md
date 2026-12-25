# Архитектурные решения (ADR)

ADR — короткая запись важного решения: контекст, варианты, выбор, последствия, как пересмотреть. Старые ADR не удаляются: если решение меняется, пишется новый ADR со ссылкой «заменяет NNNN».

| № | Решение | Статус |
|---|---|---|
| [0001](0001-rust-core-and-clean-start.md) | Новое ядро на Rust с нуля, работа Codex — только как источник решений | Принято |
| [0002](0002-legacy-freeze-and-repo-layout.md) | Старый код заморожен в `legacy/qubite-v1/`, структура монорепозитория | Принято |
| [0003](0003-postgres-server-sqlite-devices.md) | PostgreSQL + pgvector на сервере, SQLite на устройствах | Принято |
| [0004](0004-clients-react-tauri-android-hybrid.md) | Один React-интерфейс, Tauri для desktop, нативный Ink на Android | Принято, оболочка Android — [0010](0010-android-kotlin-shell.md) |
| [0005](0005-fresh-accounts-single-owner.md) | Аккаунты с нуля, один owner через CLI, default deny | Принято |
| [0006](0006-subdomains-and-shared-session.md) | Модули на поддоменах, одно приложение, общая сессия | Принято |
| [0007](0007-agent-workflow-main-branch.md) | Порядок работы агента: вопросы → задача → тесты → push в main | Принято |
| [0008](0008-web-local-storage-indexeddb.md) | Локальные данные в браузере — IndexedDB, синхронизация операциями | Принято |
| [0009](0009-docs-editor-prototypes.md) | Редактор документов: два прототипа (Tiptap, Lexical), CRDT — Yjs | Предложено, выбор за владельцем |
| [0010](0010-android-kotlin-shell.md) | Android: своя оболочка на Kotlin, сайт внутри, рисование — нативное | Принято |

Шаблон нового ADR:

```markdown
# NNNN. Название
- Статус: предложено | принято | заменено NNNN
- Дата:
## Контекст
## Варианты
## Решение
## Последствия
## Как пересмотреть
```
