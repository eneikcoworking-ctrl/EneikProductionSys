# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER (RELAY ONLY UNFROZEN 2026-12-01 UTC)

**Директива Оператора (2026-12-01):** «Только релей» — разморожен **только** контур L1↔L2↔Эстетик (`eneik-autonomous-factory.service` на `Gemini 4 Hydrogen Medium/Low`).
`eneikproductionsys-backend-1`, `eneik-l1-patrol.timer`, `eneik-factory-watchdog.timer` и продукт `eneik-factory-v2` (`status=frozen`, `/etc/eneik/FACTORY_FROZEN`) **остаются замороженными** до отдельной команды Оператора.

- **Диагностика L1 (`2026-12-01 12:06 UTC`, ветка `fix/red-main-test-contract-wo13` @ `12d80084`):**
  - **Ресурсы хоста:** диск `/` = `72%` (`11G` свободно, `docker builder/image prune` = `0B`), RAM avail `1.8Gi`.
  - **Обход `budget_guard` по DeepSeek (`D003`/`D005`/`D006`):** `sovereign_host_bridge.py` (`:8095`) проверяет `eneik_budget_guard.can_use_deepseek()` и пишет расход, но Java `WorkerExecutionRouter` (`HYBRID` и `DEEPSEEK_WORKTREE`) вызывает `DeepSeekWorktreeExecutionEngine` → `DeepSeekApiClient` напрямую в `api.deepseek.com`, минуя `eneik_budget_guard.py`. Также в `eneik_budget_guard.py:241` найден латентный `UnboundLocalError` (`cached_bal` до присваивания при превышении `daily_usd`).
  - **Состояние WO #37 и `main`:** `MainHealthCircuitBreaker` в `src/` ещё отсутствует; ветка `fix/red-main-test-contract-wo13` (`12d80084`) содержит фиксы 31 теста под контракт без Jules.
- **Активная очередь L2 (строго 1 механизм за такт, без разморозки `backend`/продукта):**
  1. [ ] **Такт 1 — P0 WO #38 (Механизм №40, `docs/reports/PROGRAMMER_DIRECTIVES.md §40`):** закрыть обход `eneik_budget_guard.py` по DeepSeek в `WorkerExecutionRouter` + добавить HTTP-контракт `/budget/deepseek/*` в `sovereign_host_bridge.py` + починить `cached_bal` в `eneik_budget_guard.py:241` + попперовские тесты (Docker Maven `-m 2g` и Python unit tests).
  2. [ ] **Такт 2 — P0 WO #37 (Механизм №39, `docs/reports/PROGRAMMER_DIRECTIVES.md §39`):** `MainHealthCircuitBreaker` (`OpsAuditorService` + `AutoMergeService`).
  3. [ ] **Такт 3:** приведение `main` в зелёное состояние (проверка/интеграция `fix/red-main-test-contract-wo13`).

---

> Историческая запись заморозки от 2026-11-30 21:05 UTC:
> `eneik-l1-patrol.timer` и `eneik-factory-watchdog.timer` — stopped + disabled; продукт `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) — `status=frozen`, open PR=0; `/etc/eneik/FACTORY_FROZEN` активен для всего, кроме релея.

---

# ИСТОРИЧЕСКИЙ СТАТУС (до заморозки): ACTIVE_AUTONOMOUS_WORK_ORDER — WO #37 (P0: `MainHealthCircuitBreaker` — красный `main` останавливает генерацию дублей и разрешает мёрж ремонтного PR)

- **Время обновления L1 (патруль):** `2026-11-30 21:00 UTC` (продукт `eneik-factory-v2` `HEAD = 3584affc` от `18:25 UTC`, `CI main = failure` → `MeasurementStorageMigrationTest` 4/4 красных, дубли Flyway-версий в `main`).
- **21:00 UTC — исполнено:** 1-строчный фикс `scripts/eneik_budget_guard.py` (`ticks >= max_ticks and credits <= 0`) применён, `test_model_policy_and_budget.py` = `8/8 green`, `eneik-autonomous-factory.service` перезапущен. Релей перестал видеть ложный `daily_cap`, но **сразу упёрся в глобальную биллинговую квоту AGY**.
- **21:00 UTC — новый корневой блокер (`agy_credits_exhausted_global`):** `429 RESOURCE_EXHAUSTED / "Your AI credits balance is too low to continue"` воспроизведён на `remotecli` (L2, `account_primary`, weekly до `2026-12-04 21:47 UTC`) **и на `remotecli3`** (worker-профиль) — то есть квота исчерпана не по профилю, а по общему биллингу аккаунта. Ни один AGY-профиль не может вести такт L1/L2/Эстетика → релей жив, но нулевой расход. Работоспособен только DeepSeek-путь backend-воркеров (`deepseek` balance `$8.17`).
- **Ресурсы хоста:** диск `/` = `71%` (`11G` свободно; `docker builder/image prune` = `0B`), RAM avail `1.2Gi`; `backend` = `UP`, `judgment-proxy` = `200 OK (deepseek)`.
- **Честный статус конвейера:** простой **9ч 12м** (`dt-1796028741`, `done = 58`, `queued: 24 → 12`, `ops_auditor_enabled=false` держит флуд). **WO #36 (`d5b72be5`) подтверждён в живом рантайме** (`DeepSeekWorktreeExecutionEngine` штатно выполняет 1-step read-only context expansion при `SCOPE_INSUFFICIENT`).
- **Диагноз тупика WO #37 (`16:45 → 18:05 UTC` — почему L2 не стартовал):**
  1. **Баг двойного учёта в `scripts/eneik_budget_guard.py:427` (`check_relay_budget`, регрессия `d2fa1e68`):** условие `if ticks >= max_ticks + credits:` ложно возвращает `daily_cap` при `ticks=52, max_ticks=48, credits=4`, потому что `record_relay_tick()` одновременно делает `ticks += 1` и `credits -= 1`. Исправление (требует `root` + `systemctl restart eneik-autonomous-factory.service`, иначе автосброс в `00:00 UTC`): `if ticks >= max_ticks and credits <= 0:`.
  2. **Залипание `WORK_ORDER_STATE` в `aesthetic`:** ручное пробуждение в `16:45 UTC` не сбросило `pending_stage`; в `16:45/17:00/17:15 UTC` релей 3 раза запускал `root` (`Gemini 4 Hydrogen (High)` → `429 RESOURCE_EXHAUSTED` за 5 c), сжёг 3 emergency-кредита. Текущий патруль автоматически сбросит `pending_stage → l2`.
- **Активный наряд L2 (без изменений, строго 1 механизм, `docs/reports/PROGRAMMER_DIRECTIVES.md §39`):**
  - [ ] **P0 WO #37 (Механизм №39, `D008`/`D013`/`D002`):** `MainHealthCircuitBreaker` — `isMainBroken()` (кэш ≤ 120 c, fail-open), `isInheritedFailure(prChecks)`; стоп-кран `OpsAuditorService.createTargetedRecoveryTask` при красном `main` (одна идемпотентная задача `Recovery: main CI green`); разрешение мёржа ремонтного PR в `AutoMergeService` при полностью унаследованных падениях; попперовские тесты; пересборка `backend`; возврат `ops_auditor_enabled=true` только вместе с брейкером.
- **Эскалация Оператору (P0, блокирует весь конвейер):** 1) **пополнить AGY-кредиты** — без этого L1/L2/Эстетик не могут ни одного такта (проверено на 2 независимых профилях; недельный лимит `account_primary` до `2026-12-04 21:47 UTC`); 2) решение по системному обходу: перевести роль L2 на **DeepSeek-мозг** (у backend баланс `$8.17`, движок `DeepSeekWorktreeExecutionEngine` уже рабочий) — это отдельный механизм №40, требует наряда; 3) простой `dt-1796028741` продолжается (`08:52 → 21:00 UTC`, **12ч 08м**, `done = 59`), эпизод не закрыт объективно.
- **Честная оценка продукта:** `main` красный не из-за бизнес-логики, а из-за дублей Flyway-версий (`V20261129223435304 ×8`, `V…31345 ×3`, `V…25330 ×2`) в `MeasurementStorageMigrationTest`; 34 открытых PR (23 из них `Recovery:`), новые ветки прогоняются и умирают в GC-петле (`BranchGarbageCollector` → requeue off fresh main), т.к. унаследованное падение CI не отличается от собственного.
