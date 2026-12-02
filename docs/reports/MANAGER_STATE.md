# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #52 (D001/D003/D013: Перевод продуктовых воркеров на каскад Философа `LOCAL_AGY`)

- **Приёмка L1 и статус (2026-12-02 20:09 UTC):**
  - [x] **P0 WO #50** (`14681faf`) и **P0 WO #51** (`cbc1e699`, `AESTHETIC_PASS` `7500dbe3`) приняты; `/actuator/health -> UP`.
  - **Ресурсы хоста:** `free -h` = `1.0Gi` avail / `3.7Gi`; `df -h /` = `71%` (`26G/38G`, порог `<70%` требует `docker builder prune -f && docker image prune -f`).
  - **Директива Оператора (подтверждена 2026-12-02):** фикс `DeepSeekWorktreeExecutionEngine` отменён. Все продуктовые воркеры переводятся на каскад Философа (`Gemini 4 Hydrogen (Medium)` -> `Gemini 4 Neon (Medium)`).
- **Активный наряд для L2 (ровно 1 контур — маршрутизация воркеров на каскад Философа):**
  1. **[docker-compose.yml](file:///opt/EneikProductionSys/docker-compose.yml#L192-L194):** сменить дефолты на `WORKER_ENGINE_MODE:-LOCAL_AGY` и `DEEPSEEK_ENABLED:-false` (и проверить, что в `SystemSettingsService` ключ `worker_engine_mode` не зафиксирован как `HYBRID`).
  2. **[sovereign_host_bridge.py](file:///opt/EneikProductionSys/scripts/sovereign_host_bridge.py#L29):** сменить дефолт `SOVEREIGN_BRIDGE_PROVIDER` с `"deepseek_first"` на `"agy_only"`, чтобы `/execute-agy` сразу шёл через `select_agy_models()` (`Gemini 4 Hydrogen (Medium)` -> `Gemini 4 Neon (Medium)`).
  3. **[LocalAgyCommandBuilder.java](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/worker/agy/LocalAgyCommandBuilder.java#L16-L17):** заменить устаревшие `gemini-3.8-flash-medium` и `gemini-3.8-pro` на `Gemini 4 Hydrogen (Medium)` и `Gemini 4 Neon (Medium)`.
  4. **Заслоны (Docker Maven `-m 2g`):** обновить и прогнать `WorkerExecutionRouterTest`, `LocalAgyCommandBuilderTest`, `CynefinModelRoutingTest` (`100% GREEN`).
  5. **Выкат и проверка:** `docker compose up -d --build backend`, перезапустить `eneik-sovereign-bridge.service`, проверить `/actuator/health -> UP`, коммит `feat(d001,d013): ...` и отчёт в `PROGRAMMER_STATE.md`.
