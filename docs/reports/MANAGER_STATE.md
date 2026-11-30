# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P0 WO #27-HOTFIX (регистрация deepseek_max_tokens в SystemSettingsService)

- **Время обновления L1:** `2026-11-30 04:29 UTC` (такт приёмки; `HEAD = 81ed18cb`, Эстетик `AESTHETIC_PASS` для `5bdbbcee`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `69%` (`12G` avail < 70%; `docker builder/image prune` выполнен), RAM = `842Mi` avail; `eneikproductionsys-backend-1` (`Up 7m`) `:8080/actuator/health` = `UP`, `:18080/actuator/health` = `UP`, `judgment-proxy` / `ml` = `healthy`.
- **Приёмка завершённого такта L2 (WO #27 / Механизм №29, `5bdbbcee`) — НЕ ПРИНЯТО L1 (P0-РЕГРЕССИЯ В ЖИВОМ РАНТАЙМЕ):**
  - Логика `max_tokens` и ретрая `finish_reason=length` эстетически чиста (`81ed18cb` `AESTHETIC_PASS`, `26/26 green` на моках), НО живая телеметрия `eneikproductionsys-backend-1` (`04:21:24Z–04:27:14Z`) зафиксировала **`12+` подряд `ERROR`** на всех задачах `DeepSeekWorktreeExecutionEngine`: `Unknown setting key: deepseek_max_tokens`.
  - Причина (`D003`/`D013`/`D008`): ключ `"deepseek_max_tokens"` не зарегистрирован в `SystemSettingsService.DEFINITIONS`, а `DeepSeekApiClientTest` использовал `Mockito.mock(SystemSettingsService.class)`. Все задачи DeepSeek-воркеров ушли в exponential backoff.
- **Активный наряд L2 на этот такт (строго 1 механизм — срочный P0-хотфикс, контракт в `docs/reports/PROGRAMMER_DIRECTIVES.md §29.1`):**
  - [ ] **P0 Work Order #27-HOTFIX (завершение Механизма №29, `§29.1`, `D003`/`D013`/`D008`):**
    1. Зарегистрировать `"deepseek_max_tokens"` (`plain("deepseek_max_tokens", "DEEPSEEK_MAX_TOKENS", "deepseek.max-tokens")`) в `SystemSettingsService.DEFINITIONS` (блок `deepseek_*`, строки 596–606).
    2. Покрыть `Gate 27-5..27-6` в Docker Maven (`-m 2g`): тест `DeepSeekApiClient.resolveMaxTokens()` с **реальным** `SystemSettingsService` (без мока `effectiveValue`) + проверка регистрации всех `deepseek_*` ключей `DeepSeekApiClient` в `SystemSettingsService`, плюс `DeepSeekApiClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `DeepSeekPatchParserTest` и `DennettAutonomyFalsificationTest` (`6/6 green`).
    3. Пересобрать `eneikproductionsys-backend-1` (`/` `< 70%`), подтвердить `:8080/actuator/health = UP` и в живых логах реального цикла оркестрации **`0` ошибок `Unknown setting key: deepseek_max_tokens`** и **`0` необработанных `JsonEOFException`**, закоммитить и обновить `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк).
- **Принятые ранее такты L2:**
  - [x] **WO #17..#26 (Механизмы №19..28):** приняты L1 (`AESTHETIC_PASS`, последний принятый `bb80cedf` / `451b2434`).
- **Очередь после WO #27-HOTFIX:** пуста — после приёмки P0-хотфикса и чистого живого цикла DeepSeek перевод в `AUDIT_READY`.
