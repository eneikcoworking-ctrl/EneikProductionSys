# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 17:07 UTC` (срочный P0-наряд по директиве Оператора `17:07 UTC`: один актуальный проект `eneik-factory-v2`, надстройки включаются по сбоям и результатам, чиним автономность ядра Фабрики).
- **Приёмка WO #16 (`71ea085c`):** технически выполнен (`6/6 unittest`, `DennettAutonomyFalsificationTest` green), но **отложен в архив вторичных обвязок** — по директиве Оператора приоритет переключён на устранение реального сбоя ядра Фабрики, из-за которого `eneik-factory-v2` стоит в `SYSTEM_STALLED`.
- **Живой диагноз сбоя (`eneik-factory-v2`, `a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
  - `GET /api/projects/{id}/flow-core` → `currentState = SYSTEM_STALLED` (`60+` мин простоя, `queuedTasks = 1`, `activeTasks = 0`).
  - На GitHub `eneikdru/eneik-factory-v2` создан Фабрикой и содержит `main` (`pushed_at=16:19:46Z`), но внутри `eneikproductionsys-backend-1` зеркало `/var/lib/eneik/mirrors/eneik-factory-v2.git/config` **не имеет `url = ...` в `[remote "origin"]`** и `0` веток (`show-ref` пуст).
  - `GitWorktreeExecutionManager.resolveBaseRepo()` (строки 100–116) при существующей папке зеркала не проверяет `remote.origin.url`, молча глотает сбой `git fetch origin` и роняет воркера с `git exit 128`.
- **Активный такт L2 — Work Order #17 (Механизм №19, P0, `D013`/`D002`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §19):**
  - **Цель:** починить самовосстановление пустого/битого bare-зеркала без `remote.origin.url` в `GitWorktreeExecutionManager.java` (0 правок в `LOCKED_AUTONOMY` и в репозитории продукта, 0 ручных правок зеркала).
  - **Заслон:** попперовский тест в `GitWorktreeExecutionManagerTest.java` на пустом bare-mirror без `remote.origin.url` + зелёный прогон в Docker Maven (`-m 2g`) + пересборка `eneikproductionsys-backend-1` + живое подтверждение, что Фабрика сама восстановила зеркало и вывела `eneik-factory-v2` из `SYSTEM_STALLED`.
- **Ответственный механизм:** `GitWorktreeExecutionManager` (`resolveBaseRepo` / `resyncMirrorWithOriginMain`).
- **Курс:** надфабричная эстафета работает строго по реальным сбоям и результатам Фабрики; никаких внешних костылей, пока ядро стоит.
