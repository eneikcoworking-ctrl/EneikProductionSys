# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER

- **Время обновления L1:** `2026-11-29 18:14 UTC` (эмпирический разбор живого диспатча `7c112bb4` в `18:07–18:13 UTC`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `68%` (`12G` avail, норма `< 70%`), RAM = `830Mi` avail, `:8080/actuator/health` = `UP`, `eneik-sovereign-bridge` (`:8095`) = `ok` и доступен из контейнера (`remotecli3..10`).
- **Подтверждение WO #17 (`235fb331`):** **СРАБОТАЛ В БОЮ (`18:07:24Z`)** — bare-зеркало `/var/lib/eneik/mirrors/eneik-factory-v2.git` самовосстановилось, worktree создался, воркер `LOCAL_AGY` (`remotecli3`) стартовал.
- **ЖИВАЯ ЭСКАЛАЦИЯ (почему воркеры сейчас в тупике станка, задача `7c112bb4` ушла в backoff до `19:13:57Z`):**
  1. **Тупик A (`JulesDispatchService.java:1161`, `D002`/`D013`):** через 58 сек (`18:08:25Z`) `pollStatus()` ложно убил **живую** сессию `LOCAL_AGY` (`5a05a215`, `ext=local-agy-d7d5801f...`) с диагнозом `has no active worker thread after restart`, т.к. при fallback `DeepSeek -> LOCAL_AGY` создаётся новая запись сессии, чей UUID не добавлен в `activeSovereignSessionIds`.
  2. **Тупик B (`LocalAgyCliClient`):** вызов `http://host.docker.internal:8095/execute-agy` получил `request timed out` через `195s` (`18:07:27 -> 18:10:42Z`), после чего клиент **продублировал** тот же запрос на `172.17.0.1:8095/execute-agy` ещё на `195s` (`-> 18:13:57Z`), завершив диспатч отказом `All Sovereign Host Bridge endpoints failed`.
  3. **Сопутствующий шум (`DeepSeekApiClient`):** ключ `****cli3` даёт `HTTP 401 Authentication Fails`, вызывая лишний цикл `worktree create -> 401 -> teardown -> LOCAL_AGY fallback`.
- **Регламент L2 (Worker-First / Escalation-Only Surgeon):** после закрытия **WO #18** и **WO #19** L2 переходит в `STANDBY_ESCALATION_ONLY`.
- **Активный наряд L2 #1 — Work Order #18 (Механизм №20, P0, `D007`/`D013`/`D008`, `PROGRAMMER_DIRECTIVES.md` §20):**
  - В `ClaimService.java` ввести каузальную классификацию отказов и `runtimeBootInstant`, аннулируя устаревшие инфраструктурные cooldown-ы из прошлого рантайма (сохраняя 100% backoff для квот `429` и отказов текущего рантайма).
  - Заслон: `Gate 18-1..18-3` в `ClaimServiceTest.java` + `ProjectFlowServiceTest` + `DennettAutonomyFalsificationTest` в Docker Maven (`-m 2g`) → пересборка `eneikproductionsys-backend-1` → коммит + отчёт.
- **Эскалация L2 #2 — Work Order #19 (Механизм №21, P0, `D002`/`D013` — прямой тупик воркеров `LOCAL_AGY`):**
  - В `JulesDispatchService.java` (`pollStatus` / fallback-роутинг `WorkerExecutionRouter`) гарантировать, что UUID каждой активной fallback-сессии `LOCAL_AGY` регистрируется в `activeSovereignSessionIds` (или проверяется по активной задаче/потоку `pool-2`), исключая ложное убийство живого воркера через 58 сек.
  - В `LocalAgyCliClient` разделить connect-timeout и read-timeout (не перебирать резервные IP того же моста при read-timeout уже принятого `/execute-agy` и дать достаточный read-timeout для генерации `agy`), покрыв тестом-заслоном в Docker Maven.
