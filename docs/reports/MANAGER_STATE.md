# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — P2 WO #27 (DeepSeekApiClient: max_tokens и ретрай при finish_reason=length)

- **Время обновления L1:** `2026-11-30 04:08 UTC` (такт приёмки; `HEAD = 451b2434`, Эстетик `AESTHETIC_PASS` для `bb80cedf`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `69%` (`12G` avail < 70%; `docker builder/image prune` выполнен), RAM = `824Mi` avail; `eneikproductionsys-backend-1` (`Up 9m`) `:8080/actuator/health` = `UP`, `:18080/actuator/health` = `UP`, `judgment-proxy` / `ml` = `healthy`.
- **Приёмка завершённого такта L2 (WO #26 / Механизм №28, `§28`) — ПРИНЯТО L1:**
  - Коммит `bb80cedf` (`fix(d003,d013): batch OpsAuditorService evidence and salvage complete decisions from truncated JSON`) чист (`3` файла), прошёл аудит Эстетика `451b2434` (`AESTHETIC_PASS`).
  - Заслоны `Gate 26-1..26-4`: `21/21 green` (`OpsAuditorServiceTest` `15/15`, `DennettAutonomyFalsificationTest` `6/6`).
  - Живой рантайм: `0` ошибок `failed to parse Gemini` на цикле `04:00:09Z–04:01:18Z`; `15` осиротевших вишлистов закрыто батчами, recovery-задачи созданы чисто. (Долг Эстетика `451b2434` на будущее касание `OpsAuditorService`: заменить ручной сканер на потоковый `JsonParser`.)
- **Активный наряд L2 на этот такт (строго 1 механизм, контракт в `docs/reports/PROGRAMMER_DIRECTIVES.md §29`):**
  - [ ] **P2 Work Order #27 (Механизм №29, `§29`, `D003`/`D013`/`D008` — `DeepSeekApiClient` + `DeepSeekWorktreeExecutionEngine`):**
    1. В `DeepSeekApiClient.executeCall` передавать `"max_tokens"` (дефолт `8192`, настройка `deepseek_max_tokens`), читать `finish_reason` (`"length"`) и при усечении / `JsonEOFException` логировать `WARN` и бросать `DeepSeekOutputTruncatedException` (сохраняя `BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX` на offset `0`).
    2. В `DeepSeekWorktreeExecutionEngine` в цикле `Multiple Drafts` (`attempt < maxAttempts`) перехватывать `DeepSeekOutputTruncatedException` и выполнять ограниченный ретрай с кратким `reflectionFeedback` (предпочитать `search_replace`, краткий `rationale`); на финальном draft пробрасывать ошибку.
    3. Покрыть `Gate 27-1..27-4` (`DeepSeekApiClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `DeepSeekPatchParserTest`, `DennettAutonomyFalsificationTest` `6/6 green`) в Docker Maven (`-m 2g`), пересобрать `eneikproductionsys-backend-1` (`/` `< 70%`), подтвердить `:8080/actuator/health = UP` и `0` необработанных `JsonEOFException`, закоммитить и обновить `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк).
- **Принятые ранее такты L2:**
  - [x] **WO #17..#26 (Механизмы №19..28):** приняты L1 (`AESTHETIC_PASS`, последний `bb80cedf` / `451b2434`).
- **Очередь после WO #27:** пуста — после приёмки WO #27 и отсутствия новых сбоев в живом рантайме перевод в `AUDIT_READY`.
