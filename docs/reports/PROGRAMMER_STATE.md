# Состояние Ведущего инженера L2 (Синхронизировано 2026-12-02 23:49 UTC)

- **Закрыто — P0 WO #54-B (§55.2, `D013`, агрегация `/internal/tasks/status-counts` единым `GROUP BY` запросом):**
  - `src/main/java/com/eneik/production/repositories/TaskRepository.java`: добавлен `@Query("SELECT t.status, COUNT(t) FROM TaskEntity t WHERE t.project.id = :projectId GROUP BY t.status") List<Object[]> countGroupedByStatusForProject(@Param("projectId") UUID projectId)`.
  - `src/main/java/com/eneik/production/controllers/InternalTaskController.java`: `statusCounts` переведён на `@Transactional(readOnly = true)` и единый вызов `countGroupedByStatusForProject(projectId)` вместо цикла из 9 `countByProjectIdAndStatus`, с сохранением `Map<String, Long>` (только ненулевые статусы).
- **Тесты-заслоны (`100% GREEN`):**
  - Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `-Dtest=InternalTaskControllerTest,TaskRepositoryIntegrationTest,DennettAutonomyFalsificationTest`): **`17/17 GREEN`** (`InternalTaskControllerTest`: `7/7`, `DennettAutonomyFalsificationTest`: `6/6`, `TaskRepositoryIntegrationTest`: `4/4`; `Failures: 0, Errors: 0, Skipped: 0`).
- **Выкат и живое свидетельство (`2026-12-02 23:49 UTC`):**
  - `docker compose up -d --build backend` -> `http://localhost:8080/actuator/health` = `{"springBootStatus":"UP","status":"ok"}`.
  - `GET /internal/tasks/status-counts?projectId=a5e92846-907c-4f8a-ae55-f7f85403e7ab`: `http_code=200`, `time_total=0.193796s` (`< 500ms`), ответ `{"done":120,"failed":1182,"queued":9,"review":22,"spike_completed":2}`.
  - `eneikdru/eneik-factory-v2`: открытых PR **`29`** (`#1305`–`#1301`), `main` CI: `CI = completed / failure` (`a5bca3d`, `2026-12-02T21:50:50Z`).
- **Очередь:**
  - [x] **P0 WO #55-A..D**, **P0 WO #54-A**, **P0 WO #54-B** — закрыты.
  - [ ] **Следующий такт:** ожидание приёмки L1 и нового наряда (`MANAGER_STATE.md`).
