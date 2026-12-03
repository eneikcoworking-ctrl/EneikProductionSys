# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #60-B (2026-12-03 01:05 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до `PROXY_LEAK_COUNT: 0` в `backend` **И** зелёного `main` CI `eneik-factory-v2` (со слитым recovery-PR и 0 коллизий Flyway).

## Приёмка и диагностика L1 (2026-12-03 01:05 UTC)
1. **Частичное выполнение WO #60 (`996bbb6f`):** L2 перевёл `LocalVerificationRunner` с `mvn test-compile` на `mvn test` (`16/16 GREEN`, `backend` пересобран: `:8080/actuator/health` = `ok`/`UP`, `ProxyLeakTask` = `0`).
2. **Что осталось от директивы `2026-12-03 00:50 UTC`:** в `scripts/sovereign_host_bridge.py:533` всё ещё `["mvn", "test-compile"]`; в `LocalAgyWorktreeExecutionEngine.java:191,259,532` и `DeepSeekWorktreeExecutionEngine.java:55,364,894` `truncateLogs(..., 500)` режет Surefire-ошибки до `MojoFailureException`/`Scanning for projects...`, а `maxAttempts`/`MAX_DRAFT_ATTEMPTS` = `3` (нужно `4` при `Dynamic Scope Expansion`); в `AutoMergeService.java:1392-1402` (`isMainCiRecoveryPr`) не проверяется `reviewTask.getPayload().path("toc_constraint_ref")`.
3. **Телеметрия хоста и продукта:** `/` = `71%` (`26G/38G`, `11G` свободно; `docker builder/image prune` = `0B`), RAM `813Mi` available; `eneikdru/eneik-factory-v2`: `34` open PRs, `main` CI `failure` (`a5bca3d`, run `46978743164`), `merged_code_prs = 0`.

## ОДИН текущий такт L2 — P0 WO #60-B (`D008`/`D003`/`D013`, [§57](PROGRAMMER_DIRECTIVES.md))
1. **`scripts/sovereign_host_bridge.py:533`:** заменить fallback `["mvn", "test-compile"]` на `["mvn", "test"]`.
2. **Фидбек Surefire и `maxAttempts = 4` (`LocalAgyWorktreeExecutionEngine.java` + `DeepSeekWorktreeExecutionEngine.java`):** извлекать в `reflectionFeedback` реальные строки падений (`<<< FAILURE!`, `<<< ERROR!`, `AssertionFailedError`, `Failures:`, `[ERROR]`) вместо слепых 500 символов; при `Dynamic Scope Expansion` разрешать `maxAttempts = 4`.
3. **`AutoMergeService.isMainCiRecoveryPr` (`:1392-1402`):** поддержать `payload.toc_constraint_ref == "MAIN_CI_RECOVERY"`.
4. **Попперовские тесты-заслоны (Docker Maven `-m 2g`) + выкат и живое свидетельство:** `LocalVerificationRunner` (`passed() == false` на `.sql` + падающем JUnit), `LocalAgy`/`DeepSeek` (`AssertionFailedError` в excerpt), `AutoMergeServiceTest`, `DennettAutonomyFalsificationTest` (`100% GREEN`); пересборка `backend`, `:8080/actuator/health -> ok`, `ProxyLeakTask = 0`, ссылка на recovery-PR и зелёный `main` CI `eneikdru/eneik-factory-v2`. Фиксация: `fix(...)` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
