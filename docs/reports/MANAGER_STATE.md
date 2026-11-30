# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #25 (AutoMergeService Sovereign Ownership Gate)

- **Время обновления L1:** `2026-11-30 03:02 UTC` (экстренное снятие `AUDIT_READY` по живому эмпирическому замеру `eneikproductionsys-backend-1`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `69%` (`12G` avail; релей фиксировал `70.0%` на пике), RAM = `1.0Gi` avail; `:8080/actuator/health` = `UP`, `:8093/health` = `ok` (`deepseek`), `:8095/health` = `ok` (`8/8 remotecli3..10`), модельная эскалация = `tier: high` (`no_progress_for_11078s > 7200s`).
- **Эмпирический факт по продукту `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
  - `flow-core`: `QUEUED`, `mainCiGreen = true`, `done = 5`, `review = 2` (**PR #18**, **PR #19**), `queued = 8`, `active = 0`, `blocked = 0`, `failedTasksTotal = 27`; вишлисты `40` (`38 converted_to_task`, `2 dismissed`).
  - **Коренная причина простоя > 2 часов (`01:39–02:54 UTC`):** `Sovereign Judgment Reviewer` одобряет суверенные PR (`#15`, `#17`, `#18`, `#19`, `ciStatus=success`), но `AutoMergeService.java:1193` отклоняет мерж с `owner_mismatch` (`branch worker/<taskId> does not contain Jules session token deepseek-...`), после чего `BranchGarbageCollectorService` через ~60m закрывает PR как `stagnated`, и цикл повторяется бесконечно.
- **Активный наряд L2 (строго 1 механизм за такт):**
  - [ ] **P0 Work Order #25 (Механизм №27, `§27`, `D003`/`D013`/`D008`):** признать суверенные ветки `worker/<taskId>` в ownership-предикате `GitHubPullRequestService` / `AutoMergeService` (`lines 1020, 1193, 2181`) с защитой от cross-task spoof и сохранением legacy Jules + closeout exclusion (`Gate 25-1..25-4`, пересборка `backend`, живое подтверждение мержа PR #18/#19). Спецификация: `docs/reports/PROGRAMMER_DIRECTIVES.md` §27.
- **Принятые ранее такты L2:**
  - [x] **WO #17..#24 (Механизмы №19..26):** приняты L1 (`AESTHETIC_PASS`, последний `2a3be3b5`).
- **Очередь на следующий такт (НЕ трогать в WO #25):**
  - [ ] **P1 Work Order #26 (кандидат):** `OpsAuditorService` усечённый JSON (`Unexpected end-of-input: expected close marker for Array`, `03:00:04Z`), блокирующий очистку осиротевших `converted_to_task` вишлистов.
