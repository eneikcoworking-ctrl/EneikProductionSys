# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время выдачи наряда L1:** `2026-11-29 15:39 UTC` (одобрено Оператором Дмитрием Ефремовым — старт Шага 0 Фабрики 2.0).
- **Ресурсы хоста (гигиена L0 выполнена):** диск `/` = **69%** (`< 70%`, `12G` avail после `docker builder prune -a -f`, `700.5MB` очищено), RAM `1.0Gi` avail; `:8080` `UP`, `eneik-autonomous-factory.service` активен (`pending_stage=l2`).
- **Активный такт L2 — Work Order #15 (Механизм №17, `D003`/`D002`/`D008`, `docs/reports/PROGRAMMER_DIRECTIVES.md` §17):**
  - **Цель:** устранить блокер онбординга `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) — `H2 22001` на `projects.github_repository_status VARCHAR(512)` (901 симв.) и double-fault в `ProjectFlowService.createProject` (`catch`).
  - **Требования:**
    1. Миграция `V149__widen_project_provisioning_status_columns.sql`: расширить `github_repository_status` (и `linear_project_status`) до `VARCHAR(4096)` + идемпотентно дозаполнить `repository_url`, `repo_url`, `github_repository_id='1476742914'`, `github_repository_status`, `factory_status` для `a5e92846-907c-4f8a-ae55-f7f85403e7ab` (только если `repository_url IS NULL`).
    2. Обновить `@Column` в `ProjectEntity`, добавить безопасное усечение/нормализацию статусных полей в `ProjectFactoryService`/`ProjectEntity` и защиту от double-fault в `ProjectFlowService.createProject` (`catch`). Логику автономии Деннетта не ослаблять (`DennettAutonomyFalsificationTest` 100% green).
    3. Попперовские заслон-тесты (`D008`) в Docker Maven (`-m 2g`): 901+ и 4096+ символов статуса, double-fault guard, `FlywayMigrationValidationTest`, `DennettAutonomyFalsificationTest`.
    4. Пересобрать `backend`, проверить в живом `/api/projects`, что `eneik-factory-v2` получил `repositoryUrl = https://github.com/eneikdru/eneik-factory-v2` и `factoryStatus != null`. Ручных правок репозиториев продуктов нет.
- **Следующий этап после приёмки L1 по WO #15:** подача первого продуктового вишлиста **`EWO-01`** в `eneik-factory-v2` строго через штатный конвейер `LOCAL_AGY`.
