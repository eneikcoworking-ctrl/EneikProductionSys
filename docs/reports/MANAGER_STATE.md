# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 16:43 UTC` (standby снят; режим **«Полный автопилот»** — Management by Exception по директиве Оператора `16:17 UTC`, пакет `EWO-01..EWO-05` утверждён целиком).
- **Приёмка WO #15 (Механизм №17, `48b84c9c`):** **ПРИНЯТ** (`29/29 green`, `DennettAutonomyFalsificationTest` `6/6`, `AESTHETIC_PASS`, `V149` активна, `eneik-factory-v2` онбордирован).
- **Живой замер `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
  - `entity_leak_guard.py` → **`CLEAN (0 leaks)`**; `mainCiGreen = True`, `failedTasksTotal = 0`, `doneTasks = 1`, `queuedTasks = 1` (задача `7c112bb4-...` в backoff до `17:06:33Z`).
  - `currentState = DECOMPOSING`: `[EWO-01]` (`7c7ada6f-d12f-4f30-a2f4-db3d09755f5d`, `pending`) стоит в штатной очереди за `1889fcb5-...` (`compiling`), ручных правок продукта нет.
- **Устранённый дрейф контракта (`D003` Леонелли) в наряде WO #16:** живой пробой подтверждено, что `GET /internal/tasks/status-counts` с хоста (`172.18.0.1`) возвращает `403 FORBIDDEN`. Контракт в `docs/reports/PROGRAMMER_DIRECTIVES.md` §18 уточнён на канонический публичный `GET /api/projects/{id}/flow-core` (`snapshot.counts`, `HTTP 200`) + `GET /api/wishlist?projectId=...`.
- **Ресурсы хоста (L0):** диск `/` = **69%** (`12G` avail, `< 70%`), RAM `913Mi` avail, `:8080/actuator/health` → `UP` (`eneikproductionsys-backend-1` Up 53m).
- **Активный такт L2 — Work Order #16 (Механизм №18, `D013`/`D006`/`D003`/`D008`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §18):**
  - **Цель:** реализовать детерминированный автономный фидер и сторож очереди `EWO-01..EWO-05` (`scripts/ewo_autopilot_feeder.py` + `scripts/test_ewo_autopilot_feeder.py`, Python 3 stdlib, 0 правок в `LOCKED_AUTONOMY` и продуктах).
  - **Контракт и заслоны:** стоп-краны Бучак (`entity_leak_guard > 0`, диск `>= 78%`, `:8080` down, 3 подряд stall), чтение состояния строго через `/api/projects/{id}/flow-core` + `/api/wishlist`, идемпотентная подача `EWO-(N+1)`, дайджест `docs/reports/AUTOPILOT_DIGEST.md`, 5 unit-тестов (`python3 -m unittest`) и живой `--dry-run` на `:8080` без `403`.
- **Ответственные механизмы:** `ewo_autopilot_feeder.py`, `entity_leak_guard.py`, `FlowSpineService` (`/flow-core`), `ProjectFlowService` (`/api/wishlist`).
- **Курс:** после приёмки WO #16 очередь `EWO-01..EWO-05` идёт полностью автономно; эскалация Оператору только при стоп-кране Класса C (`OPERATOR_DIRECTIVES.md`).
