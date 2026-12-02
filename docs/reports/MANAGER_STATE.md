# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #53 (Такт 2) → P0 WO #54 (2026-12-02 21:03 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до закрытия WO #53 (Такт 2) и WO #54 и подтверждения реального движения задач `eneik-factory-v2` в `pending_review`/`done` без циклов дублей.

## Диагностика L1 (живые логи `eneikproductionsys-backend-1`, БД и скрипты надфабричного контура)
1. **WO #53 P0-A (`a85e0afe`) — ВЕРИФИЦИРОВАН В ЖИВОМ РАНТАЙМЕ:** `SovereignPrAcceptanceService` промоутит `qualityGatePassed=true` и переводит PR `eneik-factory-v2` (`#1221`, `#1225`, `#1235`) в `pending_review`.
2. **WO #53 P0-B — ТРЕБУЕТ НЕМЕДЛЕННОГО ЗАКРЫТИЯ:** в `21:02:44Z` `ContinuousOrchestrationService` создал очередной дубль `MAIN_CI_RECOVERY` (`1fffda69-b23f-4f48-b8ef-1002c51d6b92`), пока recovery-задачи уже находятся в `claimed`/`pending_review`/`review`/`queued`.
3. **Новая директива Оператора (`20:54 UTC`) — открыт P0 WO #54 (`PROGRAMMER_DIRECTIVES.md` §55):**
   - `scripts/autonomous_factory_relay.py` (`mark_audit_ready_if_needed()`): содержит хардкод `dmitryefremov-site` и допускает ложный `AUDIT_READY` без проверки прогресса `eneik-factory-v2` и чистоты логов.
   - `scripts/eneik_model_escalation.py`: сбрасывает таймер застоя в `medium` от коммитов `src/`/`scripts/` при `last_product_progress_count=0` (подтверждено в `/var/lib/eneik_model_escalation.json`).
   - `InternalTaskController.statusCounts` (`/internal/tasks/status-counts`): выполняет 9 последовательных `countByProjectIdAndStatus` вместо одного `GROUP BY`, деградируя под нагрузкой >8s (`flow-core` также >8s при `AUTOMERGE_PROCESSING`).

## Наряд L2 (строго 1 механизм за такт, заслон-тест обязателен; детали в `docs/reports/PROGRAMMER_DIRECTIVES.md` §54–§55)
1. **Текущий такт — P0 WO #53 (Такт 2 / P0-B):** анти-дубликат `MAIN_CI_RECOVERY` в `ContinuousOrchestrationService.java:1125+` (учитывать `claimed`, `pending_review`, `wishlistId`/`tocConstraintRef = "MAIN_CI_RECOVERY"` и открытые recovery-PR) + заслон-тест + пересборка `backend`.
2. **Следующий такт — P0 WO #54 (`§55`):**
   - **WO #54-A (`autonomous_factory_relay.py` + `eneik_model_escalation.py`):** убрать хардкод `dmitryefremov-site`, запретить `AUDIT_READY` без роста/живого прогресса `eneik-factory-v2` и при циклах ошибок в логах; убрать сброс таймера эскалации от `src/`/`scripts/` коммитов без роста `(done + pending_review)`; покрыть `scripts/test_model_policy_and_budget.py`.
   - **WO #54-B (`InternalTaskController` + `TaskRepository`):** заменить 9 последовательных `COUNT(*)` в `/internal/tasks/status-counts` на один `GROUP BY status` запрос под `@Transactional(readOnly = true)`, покрыть тестом, пересобрать `backend` и замерить latency `< 500ms`.
