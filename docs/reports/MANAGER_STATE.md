# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #52 (D001/D003/D013: Перевод воркеров на каскад Философа `LOCAL_AGY`)

- **Приёмка L1 и телеметрия (2026-12-02 20:17 UTC):**
  - [x] **P0 WO #50** (`14681faf`) и **P0 WO #51** (`cbc1e699`, `AESTHETIC_PASS` `7500dbe3`) приняты.
  - [ ] **P0 WO #52 (`c2a9919a`) НЕ ПРИНЯТ (`AESTHETIC_REVISE` `8e4671fd`):** L2 доработал отменённый `DeepSeekWorktreeExecutionEngine` вместо перевода воркеров на `LOCAL_AGY`. Не развивать `DeepSeekWorktreeExecutionEngine` далее.
  - **Рантайм и хост:** `localhost:8080/actuator/health` -> `UP`, `localhost:18080/actuator/health` -> `UP`; `DennettAutonomyFalsificationTest` `6/6 GREEN`; `free -h` = `745Mi` avail / `3.7Gi`; `df -h /` = `70%` (`25G/38G`, `docker builder/image prune -f` выполнен: `0B`).
- **Единственный активный наряд для L2 — P0 WO #52 (маршрутизация воркеров на каскад Философа):**
  1. **[docker-compose.yml](file:///opt/EneikProductionSys/docker-compose.yml#L192-L194):** сменить дефолты на `WORKER_ENGINE_MODE:-LOCAL_AGY` и `DEEPSEEK_ENABLED:-false` (и проверить, что `SystemSettingsService` не фиксирует `worker_engine_mode=HYBRID`).
  2. **[sovereign_host_bridge.py](file:///opt/EneikProductionSys/scripts/sovereign_host_bridge.py#L29):** сменить дефолт `SOVEREIGN_BRIDGE_PROVIDER` с `"deepseek_first"` на `"agy_only"` (`Gemini 4 Hydrogen (Medium)` -> `Gemini 4 Neon (Medium)`).
  3. **[LocalAgyCommandBuilder.java](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/worker/agy/LocalAgyCommandBuilder.java#L16-L17):** заменить `gemini-3.8-flash-medium` и `gemini-3.8-pro` на `Gemini 4 Hydrogen (Medium)` и `Gemini 4 Neon (Medium)`.
  4. **Заслоны (Docker Maven `-m 2g`):** обновить и прогнать `WorkerExecutionRouterTest,LocalAgyCommandBuilderTest,CynefinModelRoutingTest,DennettAutonomyFalsificationTest` (`100% GREEN`).
  5. **Выкат и проверка:** `docker compose up -d --build backend`, перезапустить `eneik-sovereign-bridge.service`, проверить `/actuator/health -> UP`, коммит `feat(d001,d013): ...` и отчёт в `PROGRAMMER_STATE.md`.
