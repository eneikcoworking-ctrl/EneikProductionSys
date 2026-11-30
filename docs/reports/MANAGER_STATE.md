# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — WO #37 (P0: `MainHealthCircuitBreaker` — красный `main` останавливает генерацию дублей и разрешает мёрж ремонтного PR)

- **Время обновления L1:** `2026-11-30 16:45 UTC` (`HEAD` станка = `d5b72be5`; продукт `eneik-factory-v2` `HEAD = 55e6043f`, `CI main = failure`).
- **Ресурсы хоста:** диск `/` = `71.6%` (`10.6G` свободно), RAM avail `1148Mi`; `eneikproductionsys-backend-1` = `UP` (7ч), `judgment-proxy` / `ml` = `healthy`.
- **Честный статус конвейера:** продукт стоит **7ч 49м** (`08:52 → 16:41 UTC`, `done = 58` без изменений). Причины (реестр `/var/lib/eneik_downtime_ledger.json`, эпизод `dt-1796028741`):
  1. `main_ci_red` — `55e6043f`, `MeasurementStorageMigrationTest`: 8 файлов с одной версией `V20261129223435304`;
  2. `flyway_version_collision` — дубли `V…35304x8`, `V…31345x3`, `V…25330x2`;
  3. `recovery_flood` — петля `Recovery: Test Coverage` (`PR #341 → #1018`, `~680` пустых PR, `queued` до `376`);
  4. `relay_daily_cap` — `48/48` тиков с `09:12 UTC`: патруль трижды (12:05/14:05/16:05) увидел тупик, но был заблокирован `BUDGET_GUARD`;
  5. `wo_stalled_in_stage` — WO #36 (`d5b72be5`, задеплоен, `25/25 green`) висит в стадии `aesthetic` с `09:27 UTC`.
- **Новый надфабричный механизм (внедрён L1, `scripts/idle_downtime_audit.py`, директива Оператора «анализируй каждый простой дольше 5 часов»):**
  - детекция эпизодов простоя по объективным маркерам (рост `done` / свежий коммит `main`), порог `5ч`;
  - классификация причин (`relay_daily_cap`, `main_ci_red`, `flyway_version_collision`, `recovery_flood`, `wo_stalled_in_stage`, `agy_accounts_exhausted`, `runtime_unhealthy`);
  - реестр эпизодов: `/var/lib/eneik_downtime_ledger.json` + отчёт `docs/reports/DOWNTIME_AUDIT.md`;
  - интеграция в патруль: эпизод `>= 5ч` принудительно эскалирует L1 и выдаёт **emergency-кредиты релею** (`relay_emergency_credits`, лимит `8/сутки`), пробивая `relay_daily_cap` — станок больше не может «молча ждать полуночи»;
  - тесты: `scripts/test_idle_downtime_audit.py` — `10/10 green`.
- **Аварийный тормоз L1 (временно, до деплоя WO #37):** `ops_auditor_enabled=false` (`PUT /api/settings`) — флуд остановлен (`0` новых `Recovery:`-задач за 60 c); из очереди выведено `357` дублей `Recovery: Test Coverage` (`PATCH /internal/tasks/{id}` → `failed`), `queued: 376 → 24`.
- **Активный наряд L2 (строго 1 механизм, `docs/reports/PROGRAMMER_DIRECTIVES.md §39`):**
  - [ ] **P0 WO #37 (Механизм №39, `D008`/`D013`/`D002`):** сервис `MainHealthCircuitBreaker` — `isMainBroken()` с кэшем ≤ 120 c и fail-open, `isInheritedFailure(prChecks)`; стоп-кран `OpsAuditorService.createTargetedRecoveryTask` при красном `main` (вместо лавины — одна идемпотентная задача `Recovery: main CI green`); разрешение мёржа ремонтного PR в `AutoMergeService` при **полностью унаследованных** падениях; поведенческие заслоны; пересборка `backend`; возврат `ops_auditor_enabled=true` только вместе с брейкером.
- **Порядок исполнения:** 1) `aesthetic`-приёмка WO #36 (`d5b72be5`); 2) WO #37; 3) починка `main` (снятие дублей Flyway) уже штатным путём через разрешённый мёрж ремонтного PR.
- **Открытые риски:** `90` открытых PR (из них `79` — дубли `Recovery:`, закрываются `BranchGarbageCollectorService`); `claimed: 15` задач могут выдать PR против красного `main`; `agy`-аккаунты `primary/secondary` в статусе `exhausted`.
