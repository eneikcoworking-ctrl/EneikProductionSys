# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #58 (2026-12-03 00:21 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до зелёного `main` `eneik-factory-v2` **И** отсутствия `ProxyLeakTask` в `backend`.

## Приёмка L1 (2026-12-03 00:21 UTC)
1. **Закрыто и принято:** `P0 WO #55-A..D`, `P0 WO #54-A..B`, `P0 WO #56` (`2b78b4d9`), **`P0 WO #57`** (`e3f5330e`, `AESTHETIC_PASS` `96607af7`, `53/53 GREEN` вкл. `DennettAutonomyFalsificationTest` `6/6`).
2. **Живое подтверждение WO #57:** `OperationalFlowCoreService` больше не триггерит `ProxyLeakTask`. `:8080` = `ok`, `:18080` = `UP`.
3. **Телеметрия хоста и продукта:** `/` = `70%` (`11G` свободно, `docker builder/image prune` = `0B`), RAM `830Mi` available; `eneik-factory-v2`: `26` open PRs, `main` CI всё ещё `failure` (`a5bca3d`).
4. **Выявленный блокер (подтверждено замечанием Эстетика и логами `00:20:18Z`):** `ProxyLeakTask` продолжает срабатывать на `ProjectEventLogRetentionService.trimToCeiling` (`scheduling-task-*`).

## ОДИН текущий такт L2 — P0 WO #58 (`D013`/`D010`)
1. **`src/main/java/com/eneik/production/services/ProjectEventLogRetentionService.java`:** убрать общую `@Transactional` с `trimToCeiling` (вынести `countByProjectId` и поиск границы из длинной write-транзакции) и разбить/ограничить удаление (`deleteByProjectIdAndCreatedAtBefore`) короткими батчами, чтобы одиночная H2-транзакция не удерживала Hikari-соединение до `ProxyLeakTask`.
2. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):** тест на `ProjectEventLogRetentionService` (короткие транзакции / батчевое удаление без удержания соединения) + `DennettAutonomyFalsificationTest` (`6/6 GREEN`).
3. **Выкат и живое свидетельство:** `docker compose up -d --build backend`, `:8080/actuator/health -> ok`, проверка логов `eneikproductionsys-backend-1` на отсутствие `ProxyLeakTask` (вкл. `trimToCeiling`), статус `main` CI и число open PRs `eneikdru/eneik-factory-v2`.
4. **Фиксация:** коммит `perf(d013): bound ProjectEventLogRetentionService trimToCeiling transaction` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
