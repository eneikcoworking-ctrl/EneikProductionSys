# Диагностика инцидента L1: Самовосстановление пустого/битого bare-зеркала (`WO #17`, Механизм №19)

**Дата и время форензики:** `2026-11-29 17:15 UTC`  
**Основание:** Срочная директива Оператора от `2026-11-29 17:07 UTC` (`docs/reports/OPERATOR_DIRECTIVES.md`) + контекст экосистемы (`docs/reports/ECOSYSTEM_PHILOSOPHICAL_CONTEXT.md`).  
**Классификация по RAG-корпусу:**
- `D013` (Runtime Drift) + `D002` (Invalid State / Гилберт Райл): пустой bare-репозиторий без `remote.origin.url` выдаётся за валидное базовое зеркало проекта.
- `D008` (Поппер — `KARL_POPPER_01_FALSIFICATION_HARNESS`): `getOrCreateBareMirror` игнорирует ненулевой `int exitCode` от `git fetch origin`, создавая иллюзию успешной синхронизации.
- `D003` (Сабина Леонелли — Contract Drift): рассинхронизация контракта `ProjectEntity.repoUrl / repositoryUrl` ↔ `git config remote.origin.url`.
- `D010` (Элвин Голдман — Data/Causal Lineage Loss): обрыв причинной цепи провижининга нового репозитория (`POST /api/projects` → `bare-mirror` → `worktree`).

---

## 1. Эмпирические замеры живого рантайма (`2026-11-29 17:15 UTC`)

- **Ресурсы хоста:** диск `/` = `68%` (`25G / 38G`, свободно `12G`, ниже лимита `70%`), RAM = `3.7Gi` total (`1.1Gi` available).
- **Бэкенд:** `http://localhost:8080/actuator/health` → `{"status":"ok","springBootStatus":"UP"}`.
- **Единственный активный проект:** `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`, `status=active`, `factoryStatus=ready_with_warnings`, `repo=https://github.com/eneikdru/eneik-factory-v2`). Остальные проекты (`knowledge-base-crie`, `test-fifty-first`, `test-fiftieth`, `designer-eneik`, `dmitryefremov-site`) находятся в `frozen`/`accepted`.
- **Состояние конвейера (`GET /api/projects/a5e92846-907c-4f8a-ae55-f7f85403e7ab/flow-core`):**
  - `currentState = DECOMPOSING` (после `SYSTEM_STALLED`), `queuedTasks = 1`, `activeTasks = 0`, `doneTasks = 1`, `mainCiGreen = true`, `decompositionComplete = false`.
  - В логах `eneikproductionsys-backend-1` (`17:13–17:14 UTC`): задача `7c112bb4-1beb-4799-bb89-29731834b310` застряла в `identical-unattributed-refusal backoff cooldown; skipping dispatch this cycle`.
- **Физическое состояние зеркала внутри `eneikproductionsys-backend-1`:**
  - `/var/lib/eneik/mirrors/eneik-factory-v2.git/config`:
    ```ini
    [core]
    	repositoryformatversion = 0
    	filemode = true
    	bare = true
    [remote "origin"]
    	fetch = +refs/heads/*:refs/remotes/origin/*
    ```
  - `git --git-dir=/var/lib/eneik/mirrors/eneik-factory-v2.git show-ref` → **пусто (`0` веток)**.

---

## 2. Коренная причина (Root Cause Analysis)

1. До миграции `V149` (WO #15) у `eneik-factory-v2` из-за `H2 22001` поля `repo_url`/`repository_url` в БД остались `NULL`.
2. При первом обращении `GitWorktreeExecutionManager.getOrCreateBareMirror(ProjectEntity)` вызвал `initializeBareMirror(...)` (`lines 199–201`), который при пустом `repoUrl` выполнил `git init --bare` — создав пустую папку зеркала без `remote.origin.url`.
3. После завершения онбординга (`V149`) в БД появился валидный `repo_url = https://github.com/eneikdru/eneik-factory-v2`, а на GitHub ветка `main` с `pom.xml` присутствует.
4. Однако в `GitWorktreeExecutionManager.getOrCreateBareMirror(ProjectEntity)` (`lines 100–116`) при уже существующей директории `mirrorPath`:
   - вызывается `ensureSafeOriginFetchRefspec(mirrorPath)`, который пишет только `remote.origin.fetch`, **не проверяя и не прописывая `remote.origin.url`**;
   - вызывается `runCommand(mirrorPath, 60, "git", "fetch", "origin", SAFE_ORIGIN_FETCH_REFSPEC, "--prune")`, но **возвращаемый `int` exit code (`128`) полностью игнорируется**;
   - не проверяется наличие `refs/remotes/origin/<defaultBranch>` (или `refs/heads/<defaultBranch>`), и пустой `mirrorPath` молча возвращается в `createWorktree(...)`, где `git worktree add ... HEAD` падает с `exit 128`.
5. Аналогично в `resyncMirrorWithOriginMain(ProjectEntity)` (`lines 140–156`) не обновляется `remote.origin.url` перед `git fetch` и читается только `project.getRepoUrl()` без фолбэка на `project.getRepositoryUrl()`.

---

## 3. Канонический контракт и карта ответственных механизмов

| Механизм / класс | Зона ответственности | Инвариант контракта |
|---|---|---|
| `GitWorktreeExecutionManager.resolveBaseRepository(ProjectEntity)` | Маршрутизация к системному репо, локальному клону или bare-зеркалу | Возвращает только пригодный для `createWorktree` репозиторий |
| `GitWorktreeExecutionManager.getOrCreateBareMirror(ProjectEntity)` | Жизненный цикл и синхронизация bare-зеркала под `mirrorLocks` | При наличии `effectiveRepoUrl` (`repoUrl` или фолбэк `repositoryUrl`): 1) `remote.origin.url` обязан быть установлен и актуален (с учётом GitHub token для `github.com`); 2) `fetchExit` обязан проверяться; 3) при `fetchExit != 0` или отсутствии `refs/remotes/origin/<defaultBranch>` / `refs/heads/<defaultBranch>` для bare-зеркала выполняется автоматическая переинициализация (`deleteRecursively` + `initializeBareMirror`) |
| `GitWorktreeExecutionManager.resyncMirrorWithOriginMain(ProjectEntity)` | Принудительная ресинхронизация зеркала при дрейфе истории | Использует тот же `ensureOriginRemoteUrl` + `resolveEffectiveRepoUrl` до `git fetch --force` |
| `GitWorktreeExecutionManager.createWorktree(...)` | Создание эфемерного worktree для задачи воркера | Опирается на гарантированно валидный `baseRepoPath` с `refs/remotes/origin/<defaultBranch>` или `<defaultBranch>` |
| `GitWorktreeExecutionManagerTest` + `BareMirrorPoolLifecycleTest` | Попперовский тест-заслон (`D008`) | Фальсифицирует пустое bare-зеркало без `remote.origin.url` и доказывает самовосстановление + создание worktree |

### Границы суверенитета (Запреты)
- **Запрещено** вручную править `/var/lib/eneik/mirrors/eneik-factory-v2.git` (зеркало обязано восстановиться само штатным кодом Фабрики после пересборки `eneikproductionsys-backend-1`).
- **Запрещено** трогать `LOCKED_AUTONOMY` файлы и репозиторий продукта `eneik-factory-v2`.
- **Запрещено** плодить внешние скрипты-костыли взамен починки ядра `GitWorktreeExecutionManager`.
