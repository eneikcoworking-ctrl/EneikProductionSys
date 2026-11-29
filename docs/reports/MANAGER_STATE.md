# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 17:16 UTC` (standby снят; подтверждена срочная директива Оператора `17:07 UTC` — один актуальный проект `eneik-factory-v2`, надстройки включаются по сбоям и результатам, чиним автономность ядра Фабрики).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `68%` (`12G` avail, норма `< 70%`), RAM = `1.1Gi` avail, `:8080/actuator/health` = `UP`.
- **Единственный активный фокус:** `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`, `status=active`, остальные проекты `frozen`/`accepted`).
- **Приёмка WO #16 (`71ea085c`):** технически выполнен (`6/6 unittest`, `DennettAutonomyFalsificationTest` green), но **отложен в архив вторичных обвязок** — фокус переведён на починку ядра Фабрики.
- **Живой диагноз сбоя (полная форензика: `docs/reports/INCIDENT_DIAGNOSIS_2026-11-29_WO17_BARE_MIRROR_SELF_HEAL.md`):**
  - `flow-core` для `eneik-factory-v2`: `currentState = DECOMPOSING` (после `SYSTEM_STALLED`), `queuedTasks = 1`, `activeTasks = 0`, `mainCiGreen = true`; задача `7c112bb4-1beb-4799-bb89-29731834b310` в `identical-unattributed-refusal backoff cooldown`.
  - Внутри `eneikproductionsys-backend-1` зеркало `/var/lib/eneik/mirrors/eneik-factory-v2.git/config` **не имеет `url = ...` в `[remote "origin"]`**, `git show-ref` пуст (`0` веток).
  - Коренная причина: `GitWorktreeExecutionManager.getOrCreateBareMirror(ProjectEntity)` (`lines 92–121`, вызывается из `resolveBaseRepository`) при существующей директории не проверяет `remote.origin.url`, игнорирует ненулевой `exitCode` от `git fetch origin` (`128`) и отдаёт пустое зеркало в `createWorktree`.
- **Активный такт L2 — Work Order #17 (Механизм №19, P0, `D013`/`D002`/`D008`/`D003`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §19):**
  - **Цель:** реализовать самовосстановление пустого/битого bare-зеркала (`ensureOriginRemoteUrl`, `resolveEffectiveRepoUrl`, проверка `fetchExit` + переинициализация при отсутствии целевой ветки) в `GitWorktreeExecutionManager.java` (0 правок в `LOCKED_AUTONOMY`, репозитории продукта и `/var/lib/eneik/mirrors/*`).
  - **Заслон:** попперовский тест в `GitWorktreeExecutionManagerTest.java` + `BareMirrorPoolLifecycleTest` + `DennettAutonomyFalsificationTest` в Docker Maven (`-m 2g`) → пересборка `eneikproductionsys-backend-1` → живое подтверждение самовосстановления зеркала и выхода `eneik-factory-v2` из простоя.
- **Ответственный механизм:** `GitWorktreeExecutionManager` (`resolveBaseRepository` → `getOrCreateBareMirror` / `resyncMirrorWithOriginMain`).
