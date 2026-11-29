# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 17:58 UTC` (принцип **Worker-First / L2 Escalation-Only** по директиве Оператора `17:56 UTC`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `68%` (`12G` avail, норма `< 70%`), RAM = `768Mi` avail, `:8080/actuator/health` = `UP`.
- **Единственный активный фокус:** `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`, `status=active`, вишлист `1889fcb5` в `compiling`, bootstrap-задача `7c112bb4` выходит из старого cooldown в `18:06:57 UTC`).
- **Приёмка WO #17 (`235fb331`):** **ПРИНЯТ** (`14/14 green` в Docker Maven, `eneikproductionsys-backend-1` пересобран и `UP`).
- **Новый регламент роли L2 (Worker-First / Escalation-Only Surgeon):**
  - Всю основную работу над `eneik-factory-v2` (фичи, Логику, Мемориллу, сукцессию Леса) выполняют **автономные воркеры `LOCAL_AGY` (`remotecli3..10`)**.
  - Инженер L2 включается **только для сложных системных тупиков станка**, через которые воркеры физически не могут пробиться. Плановые `WO #19..#21` сняты с обязательной очереди L2.
  - **После закрытия WO #18** L2 переходит в режим `STANDBY_ESCALATION_ONLY` (ждёт эскалации L1 только при реальном тупике воркеров, без лишних правок).
- **Единственный активный наряд L2 — Work Order #18 (Механизм №20, P0, `D007`/`D013`/`D008`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §20):**
  - **Цель (почему это тупик станка):** в `ClaimService.java` классифицировать причины отказов (`INFRASTRUCTURE_MIRROR_WORKTREE`, `QUOTA_RATE_LIMIT`, `WORKER_EXECUTION_FAILURE`), фиксировать `runtimeBootInstant` и аннулировать устаревшие инфраструктурные cooldown-ы из прошлого рантайма, чтобы воркеры запускались сразу после починки станка, сохраняя 100% backoff для квот (`429`) и отказов текущего рантайма.
  - **Заслон:** `Gate 18-1..18-3` в `ClaimServiceTest.java` + `ProjectFlowServiceTest` + `DennettAutonomyFalsificationTest` в Docker Maven (`-m 2g`) → пересборка `eneikproductionsys-backend-1` → коммит + отчёт в `PROGRAMMER_STATE.md`.
- **Ответственный механизм:** `ClaimService` (`getTaskBackoffUntil` / `readTaskBackoffFromPayload` / `isIdenticalUnattributedRefusalThrottled`).
