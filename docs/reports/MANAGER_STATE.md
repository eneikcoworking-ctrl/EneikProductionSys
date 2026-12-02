# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #48 (2026-12-02 16:28 UTC)

- **Приёмка L1 (WO #47, `§49`, `bf20d834`, Эстетик `6ca086ba` `AESTHETIC_PASS`):** **ПРИНЯТО (код и тесты); живая верификация требует дожима.**
  - `ContinuousOrchestrationService.extractFailingMainCiTests` очищен от хардкода `TelemetryMetricsServiceTest`/`InternalServiceTest`/`InternalServiceSanitizationTest`, добавлен `FAILING_TEST_CLASS_PATTERN`; шаблон `MAIN_CI_RECOVERY` очищен.
  - Заслон (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`): `33/33 GREEN` (вкл. `mainCiRecoveryDoesNotInjectHardcodedForeignTestNames` и `DennettAutonomyFalsificationTest` `6/6`).
  - **Наблюдение живого рантайма (`16:28 UTC`):** `/actuator/health` → `UP`; `7b50460f`, `e72db828`, `66890a2f` имеют статус `dismissed`, НО в `pending` остался `1f1a982e-887c-481d-8c83-5b5b22a1d29c` (`2026-12-02T16:22:41Z`, создан до пересборки `bf20d834`), содержащий старый текст `TelemetryMetricsServiceTest, InternalServiceTest`. Из-за него `ContinuousOrchestrationService` пропускает генерацию нового `MAIN_CI_RECOVERY`.
- **Закрыто:** WO #45 (`3e440f05`), WO #46 (`a9233288`), WO #47 (`bf20d834` — код/тесты).
- **Следующий ОДИН такт для L2 — P0 Work Order #48 (живая верификация чистого `MAIN_CI_RECOVERY`):**
  1. Штатно через API (`PATCH /api/wishlist/1f1a982e-887c-481d-8c83-5b5b22a1d29c/dismiss`, `X-API-Key`) закрыть устаревший `1f1a982e-887c-481d-8c83-5b5b22a1d29c`.
  2. Проверить через `GET /api/wishlist?projectId=a5e92846-907c-4f8a-ae55-f7f85403e7ab` и логи `eneikproductionsys-backend-1` (после 1 цикла ~80с), что новый `MAIN_CI_RECOVERY` wishlist создан **без** `TelemetryMetricsServiceTest`/`InternalServiceTest`, а `DennettAutonomyFalsificationTest` остаётся `100% GREEN`.
  3. Если новый `MAIN_CI_RECOVERY` содержит дефект — зафиксировать в коде и тесте; если всё чисто — отчитаться (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md` и закоммитить отчёт.
- **Ресурсы хоста (`16:28 UTC`):** `/` `71%` (`25G/38G`, `11G` свободно, `docker builder/image prune -f` → `0B`), RAM `3.7Gi` (`742Mi` available).
