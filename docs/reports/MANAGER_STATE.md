# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Активный наряд:** **P0 WO #49** (`docs/reports/PROGRAMMER_DIRECTIVES.md` §50, `D003 Contract drift` + `D008`).
- **Этап для L2:** исправить в `JulesDispatchService.java` (строго 1 механизм):
  1. Fallback-поиск open/merged compiler-PR по `worker/<taskId>` для `DEEPSEEK_WORKTREE` (`:2843-2858`), когда поиск по `externalSessionId` (`deepseek-<sessionUuid>`) не находит PR.
  2. Включить `"DEEPSEEK_WORKTREE"` в ветку суверенного ре-кью (`:2937-2938`) вместо вызова внешнего `julesApiClient.sendMessage`.
  3. Добавить попперовский тест-заслон в Docker Maven (`-m 2g`) и пересобрать `backend` (`docker compose up -d --build backend`).
- **Контекст (строго раздельно):**
  - **Контур А (Надфабричное реле):** `eneik-autonomous-factory.service` и `eneik-l1-patrol.timer` `active`; `WO #49` открыт для передачи L2 (`pending_stage=l2`).
  - **Контур Б (Фабрика и воркеры `eneik-factory-v2`):** `MainHealthCircuitBreaker` в `state=broken` (`main` красная), `MAIN_CI_RECOVERY` (`363a8612`) заблокирован именно этими двумя багами в `JulesDispatchService.java` (PR `#1170` с валидным планом отброшен как `EMPTY_COMPILER_ANSWER`).
