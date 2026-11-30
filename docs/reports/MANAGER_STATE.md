# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — WO #29 (P1: Учёт `declaredScope` в `DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope`)

- **Время обновления L1:** `2026-11-30 06:27 UTC` (приёмка WO #28 и выдача WO #29; `HEAD = 0549d132`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `70%` (`12G` avail; `docker builder/image prune -f` = `0B`, держать на контроле < 70%), RAM = `836Mi` avail; `eneikproductionsys-backend-1` (`Up 7m`, `:8080/actuator/health` = `UP`, `0` `ERROR`), `dmitryefremov-backend` (`:18080/actuator/health` = `UP`), `judgment-proxy` / `ml` = `healthy`.
- **Приёмка завершённого такта L2 (`03f61fcf`, WO #28 / Механизм №30, `§30`):**
  - **ПРИНЯТО L1 (`AESTHETIC_PASS` `0549d132`):** `git add -f .` удалён, `git add -A` + сохранение `.eneik/records/` + `unstageExcludedBuildArtifacts` и fail-fast при пустом индексе покрыты 4 поведенческими заслонами (`25/25 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `backend` пересобран и стабилен (`0` `ERROR`; живой эффект на новых PR проявится после сброса окна GitHub API rate limit).
- **Закрытые такты:** WO #17..#28 + #27-HOTFIX (Механизмы №19..30) приняты L1.
- **Активный наряд L2 (строго 1 механизм, см. `docs/reports/PROGRAMMER_DIRECTIVES.md §31`):**
  - [ ] **P1 WO #29 (Механизм №31, `D002`/`D008`/`D013`):** добавить перегрузку `isCrossStackPoisonedScope(missingFiles, repoFiles, declaredScope)` в `DeepSeekWorktreeExecutionEngine`, чтобы явно разрешённые в `declaredScope` полиглотные greenfield-файлы (например, `scripts/*.py` при наличии `pom.xml`) не блокировались как `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` (`154x` → `7 blocked`) и шли в 1-шаговый greenfield retry, сохраняя строгую блокировку для любых неавторизованных файлов чужого стека. Покрыть поведенческими тестами-заслонами (без префиксов `Gate`), сохранить `DennettAutonomyFalsificationTest` `6/6 green`, пересобрать `backend` и проверить `:8080/actuator/health = UP`.
- **Очередь кандидатов после WO #29 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine.dispatch:287` (`Search block not found`, `231x` — обернуть `applyPatches` в рефлексивный ретрай `Multiple Drafts`).
  2. `OpsAuditorService`: дедупликация префикса `Recovery:` (`TITLE VARCHAR(80)` overflow).
