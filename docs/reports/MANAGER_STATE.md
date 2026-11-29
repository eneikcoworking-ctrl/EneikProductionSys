# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 17:40 UTC` (суверенная расстановка приоритетов L1 по директивам Оператора `17:32`/`17:39 UTC`: никакой синекуры, лечим Логику и Мемориллу ради полезности Фабрики).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `68%` (`12G` avail, норма `< 70%`), RAM = `748Mi` avail, `:8080/actuator/health` = `UP`.
- **Единственный активный фокус:** `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`, `status=active`).
- **Приёмка WO #17 (`235fb331`):** **ПРИНЯТ** (`14/14 green` в Docker Maven, `eneikproductionsys-backend-1` пересобран и `UP`, 0 правок продукта и `LOCKED_AUTONOMY`).
- **Утверждённая L1 очередь приоритетов (суверенное решение Философа):**
  1. **WO #18 (P0, АКТИВЕН СЕЙЧАС — Логика ядра):** каузальная дифференциация dispatch backoff в `ClaimService` (`INFRASTRUCTURE_MIRROR_WORKTREE` vs `QUOTA_RATE_LIMIT` vs `WORKER_EXECUTION_FAILURE`) и сброс устаревших инфраструктурных cooldown-ов после починки/рестарта станка (`PROGRAMMER_DIRECTIVES.md` §20).
  2. **WO #19 (P1, СЛЕДУЮЩИЙ — Меморилла):** замкнутый эпизодический цикл обучения на исходах задач/CI/PR в `GeminiContextService` + `SovereignWorkerContextAssembler` с весами тиров `T3 >> T2 >> T1`.
  3. **WO #20 (P1 — Логика оркестрации):** устранение холостого шума `404`/`policy denied` в bootstrap-фазе новых репозиториев.
  4. **WO #21 (P2 — Грибница Леса):** `ForestSuccessionRouter` (Shadow-Run + Replay Parity + Cutover Gate) поверх вылеченных Логики и Мемориллы.
- **Активный такт L2 — Work Order #18 (Механизм №20, P0, `D007`/`D013`/`D008`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §20):**
  - **Цель:** в `ClaimService.java` классифицировать причины отказов (`INFRASTRUCTURE_MIRROR_WORKTREE`, `QUOTA_RATE_LIMIT`, `WORKER_EXECUTION_FAILURE`), фиксировать `runtimeBootInstant` и аннулировать устаревшие инфраструктурные cooldown-ы из прошлого рантайма при сохранении 100% backoff для квот (`429`) и отказов текущего рантайма.
  - **Заслон:** `Gate 18-1..18-3` в `ClaimServiceTest.java` + `ProjectFlowServiceTest` + `DennettAutonomyFalsificationTest` в Docker Maven (`-m 2g`) → пересборка `eneikproductionsys-backend-1` → коммит + отчёт в `PROGRAMMER_STATE.md`.
- **Ответственный механизм:** `ClaimService` (`getTaskBackoffUntil` / `readTaskBackoffFromPayload` / `isIdenticalUnattributedRefusalThrottled`).
