# Диагностика L1 и спецификация контрактов: WO #53 (P0-B) + WO #54 (Запрет ложного `AUDIT_READY`, честная эскалация моделей и оптимизация `/internal/tasks/status-counts`)

**Дата:** 2026-12-02 21:03 UTC  
**Основание:** Срочная директива Оператора от `2026-12-02 20:54 UTC` ([OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md)) и философский контекст ([ECOSYSTEM_PHILOSOPHICAL_CONTEXT.md](file:///opt/EneikProductionSys/docs/reports/ECOSYSTEM_PHILOSOPHICAL_CONTEXT.md)).

---

## 1. Эмпирическая диагностика рантайма и ресурсов

- **Ресурсы хоста:** диск `/` = `68%` (`24G / 38G`, `< 70%`), RAM = `789Mi` available (`3.0Gi / 3.7Gi`), Swap = `1.9Gi / 4.0Gi`.
- **Здоровье бэкенда:** `http://127.0.0.1:8080/actuator/health` → `{"status":"ok","springBootStatus":"UP"}` (`eneikproductionsys-backend-1` пересобран после коммита `a85e0afe`).
- **Проверка WO #53 P0-A (`a85e0afe`, живые логи `21:02:35–21:02:41Z`):**
  - `SovereignPrAcceptanceService` реально промоутит `qualityGatePassed=true` и переводит PR в `pending_review` (наблюдались PR `#1221`, `#1225`, `#1235` для `eneik-factory-v2`).
- **Подтверждение актуальности WO #53 P0-B (`21:02:44Z`):**
  - `ContinuousOrchestrationService` создал очередной дубль `MAIN_CI_RECOVERY wishlist 1fffda69-b23f-4f48-b8ef-1002c51d6b92`, несмотря на уже активные recovery-задачи в `claimed`, `pending_review`, `review` и `queued` (`53 requirement(s) not yet on main`).
- **Подтверждение 3 системных дефектов надфабричного контура (WO #54):**
  1. **Ложный `AUDIT_READY` и хардкод старого продукта (`scripts/autonomous_factory_relay.py:256-264, 319-343`):**
     - `mark_audit_ready_if_needed()` зашивает в баннер `dmitryefremov-site` (`L331`), не проверяет прогресс активного продукта `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) и не проверяет логи `eneikproductionsys-backend-1` на зацикленные ошибки (`did not pass the quality gate`, дубли `MAIN_CI_RECOVERY`).
     - `should_mark_audit_ready()` проверяет только отсутствие `ACTIVE_AUTONOMOUS_WORK_ORDER` и `STATUS: AUDIT_READY` в `MANAGER_STATE.md`.
  2. **Холостой сброс эскалации моделей от коммитов (`scripts/eneik_model_escalation.py:172-186`):**
     - `evaluate_escalation()` при `code_progressed == True` (новый коммит в `src/` или `scripts/`) безусловно сбрасывает `last_progress_ts = now_ts` и возвращает `tier = "medium"`, даже если `product_progress_count` (`done + pending_review` по `eneik-factory-v2`) не вырос.
     - Факт из `/var/lib/eneik_model_escalation.json`: `tier="medium"`, `reason="progress_detected(factory_code_commit)"`, `last_product_progress_count=0`.
  3. **Таймаут / деградация `GET /internal/tasks/status-counts` и `/flow-core` (`InternalTaskController.java:94-104`):**
     - `statusCounts(@RequestParam UUID projectId)` выполняет **9 последовательных** `taskRepository.countByProjectIdAndStatus(projectId, status)` в цикле (по одному на каждый `TaskStatus`).
     - Под нагрузкой H2/Hikari (`AUTOMERGE_PROCESSING` ~94s) запрос `flow-core` с `--max-time 8` не уложился в 8s (пустой ответ), а `L1_PATROL_LOG.md` (`2026-12-02 20:05:03 UTC`) зафиксировал `done=0, review=0, queued=0` из-за таймаута `status-counts`.

---

## 2. Канонические контракты и ответственные механизмы

| Механизм / Файл | Философский паттерн (RAG) | Канонический контракт |
|---|---|---|
| `scripts/autonomous_factory_relay.py` (`should_mark_audit_ready`, `mark_audit_ready_if_needed`) | `D008` Поппер + `D010` Голдман + Анти-зеркало Витгенштейна | `AUDIT_READY` запрещён, если активный продукт `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) имеет `done + pending_review == 0` / отсутствие реального движения или в логах `eneikproductionsys-backend-1` за окно наблюдения есть активные циклы `did not pass the quality gate` / дубли `MAIN_CI_RECOVERY`. Убрать хардкод `dmitryefremov-site`, использовать имя/ID активного продукта. |
| `scripts/eneik_model_escalation.py` (`evaluate_escalation`) | `D002` Invalid State + `D013` Runtime Drift + Бучак REU | Единственный сигнал прогресса, сбрасывающий таймер застоя и возвращающий `medium`, — **рост продуктового счётчика `(done + pending_review)`** по `eneik-factory-v2`. Коммиты в `src/`/`scripts/` **не сбрасывают** `last_progress_ts` и **не понижают** `high -> medium` без роста `product_progress_count` (кроме фиксации `last_code_commit` для справки). |
| `InternalTaskController.statusCounts` + `TaskRepository` | `D003` Contract Drift + `D013` Runtime Drift | Один агрегирующий SQL/JPQL-запрос `SELECT t.status, COUNT(t) FROM TaskEntity t WHERE t.projectId = :projectId GROUP BY t.status` под `@Transactional(readOnly = true)` вместо 9 последовательных `COUNT(*)`; JSON-контракт ответа `Map<String, Long>` сохраняется на 100%. |
