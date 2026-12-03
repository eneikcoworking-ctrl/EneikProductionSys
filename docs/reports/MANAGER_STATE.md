# STATUS: OPERATOR_HOLD — ФАБРИКА И РЕЛЕ ОСТАНОВЛЕНЫ ОПЕРАТОРОМ (2026-12-03 10:11 UTC)

> **ПРИКАЗ ОПЕРАТОРА:** «Остановить всю фабрику и реле пока ждём лимиты Джемини».
> Исполнено: `eneik-autonomous-factory.service` = `inactive/disabled`; таймеры `eneik-l1-patrol`, `eneik-operator-review`, `crie-dialogue-analyzer`, `site-engineer`, `aesthetic-master`, `spark-engine` = `inactive/disabled`; живой такт L2 `WO #61` (`PID 1462534`) убит вместе с Maven-контейнером. WIP сохранён: `/root/wip_backups/wip_l2_wo61_20261203_1012Z.patch` + `git stash` (`WIP L2 WO61 stopped by operator`).
> **НИКАКИХ тактов L1/L2 не запускать.** Ни один наряд не закрывать. Возобновление — только по новой директиве Оператора (после сброса лимитов Gemini или явного решения продолжить на Claude). Продуктовые контейнеры `eneikproductionsys-*` работают (`:8080/actuator/health` = `200 ok`).
> Чтобы выйти из паузы: `systemctl enable --now eneik-autonomous-factory.service` + `systemctl enable --now eneik-l1-patrol.timer` (и остальные таймеры по решению Оператора), затем `git stash pop` для восстановления WIP.

## ИСТОРИЯ: ACTIVE_AUTONOMOUS_WORK_ORDER — Приёмка кода WO #60-C / Наряд P0 WO #61 (2026-12-03 04:12 UTC)

> **STANDBY СНЯТ.** Запрещено выставлять `STATUS: AUDIT_READY` до `PROXY_LEAK_COUNT: 0` в `backend` **И** реально слитого `MAIN_CI_RECOVERY` PR + зелёного `main` CI `eneikdru/eneik-factory-v2` (`0` коллизий Flyway).

## Инфраструктурная сводка L1 (`2026-12-03 10:12 UTC`) — 6-часовой «слепой» простой L2 вскрыт и снят
1. **Корень простоя (не код фабрики):** с `04:12:27 UTC` по `10:00:49 UTC` **25 тактов L2 подряд** падали за `~4с` с `error: Your AI credits balance is too low` / `AGY_ERROR: RESOURCE_EXHAUSTED (429)` на профиле `remotecli`; `RETRY_GUARD (429)` держал паузы по `900s`, `l1_done=True`, поэтому многотактовый наряд `WO #61` не запускался вовсе — **продуктового вывода 0 за 6 часов**.
2. **Живой путь найден эмпирически:** Gemini-кредиты = `0` на всех профилях; `agy models` подтверждает `Claude Sonnet 5.5 (low|medium|high)` и `Claude Opus 5.5`, проба `remotecli --model "Claude Sonnet 5.5 (Medium)"` → `status: SUCCESS` (`1.55s`, `5215` in-tokens). Drop-in `/etc/systemd/system/eneik-autonomous-factory.service.d/credits-fallback.conf` (`10:06 UTC`) перевёл **HIGH**-тир на Claude, а L1 (`10:10 UTC`) добавил туда же **базовый** тир (`ENEIK_RELAY_MODEL/L1/L2/AESTHETIC`), чтобы возврат эскалации в `medium` не уронил роли обратно в Gemini `429`.
3. **Подтверждение живого запуска:** `10:07:42 UTC` — `Такт [remotecli] (модель=Claude Sonnet 5.5 (Medium), таймаут 1200s)`, `PID 1462534`; это **такт 1 наряда `WO #61`**. `eneik-autonomous-factory.service` = `active`, `daemon-reload` выполнен.
4. **Продуктовое состояние (замер по GitHub API `eneikdru/eneik-factory-v2`):** последний прогон `main` CI — `a5bca3d5`, run `46978743164`, `failure`, `2026-12-02 21:50:50Z`; новых коммитов в `main` **нет 12+ часов**; `merged PR = 0`; открыто **4** PR (`#1167–#1170`, созданы `16:16–16:31Z` 2 декабря, т.е. «зависшее» наследство). `#1342` закрыт `03:59:24Z` без слияния.
5. **Гигиена/живость:** `/` = `71.4%` (`10.6 GB` свободно, после `builder/image prune`), `backend :8080/actuator/health` = `ok`/`UP`, `Flow Core tasks(done=324, review=0, queued=0)`.

## Диагностика L1 и приёмка такта WO #60-C (`f4d6c070`, 2026-12-03 04:12 UTC)
1. **Код `WO #60-C` ПРИНЯТ с оговоркой:** `AutoMergeService.judgeQuineanEpistemicBoundary` получил пропуск для `MAIN_CI_RECOVERY`, `48/48 GREEN`, `backend` пересобран (`:8080/actuator/health` = `ok`/`UP`, `ProxyLeakTask = 0`).
2. **Почему `main` всё ещё красный (срочная директива 04:06 UTC, [диагностика](INCIDENT_DIAGNOSIS_2026-12-03_WO61_MAIN_CI_RECOVERY_LINEAGE_AND_BRIDGE.md)):**
   - **Обрыв родословной `W_root -> W_slice -> Task` (`D010`/`D003`):** `ProjectFlowService.compileSliceMetadata` (`:3418`) через `TechnicalLeadCompiler.compile` (`:460`) перезатирает `tocConstraintRef` на срез LLM, поэтому `isMainCiRecoveryPr` (`AutoMergeService:1392`) и `isMainCiRecoveryTask` (`ContinuousOrchestrationService:1306`) возвращают `false` (так PR `#1342` упал с `REJECTED_QUINEAN_CORE_VIOLATION`); кроме того, `executeMerge` (`:1336`) не сбрасывает `mainHealthCircuitBreaker` при полностью зелёном `MAIN_CI_RECOVERY` PR.
   - **Обрезка промпта `110KB` (`D013`):** `scripts/sovereign_host_bridge.py` (`PID 451226`, запущен `Dec 02 20:19 UTC` без рестарта) режет промпты `>110KB` через `argv`; `buildFlywayCollisionBrief` (`:797`) ищет тесты только по `fileName` без префикса версии `entry.getKey()`.
3. **Ресурсы хоста:** `/` = `72%` (`26G/38G`), RAM `782Mi` available.

## ОДИН следующий такт L2 — P0 WO #61 (`D010`/`D003`/`D008`/`D013`, [§58](PROGRAMMER_DIRECTIVES.md))
1. **Родословная и invalidation (`ContinuousOrchestrationService`, `ProjectFlowService`, `TechnicalLeadCompiler`, `AutoMergeService`):** сохранять `tocConstraintRef = "MAIN_CI_RECOVERY"` и `payload.toc_constraint_ref` через `W_slice` (при `collisionBrief` — `BARCAN-TAG-08`), проверять `originWishlistId` в `isMainCiRecoveryPr`/`isMainCiRecoveryTask`, вызывать `mainHealthCircuitBreaker.invalidate(project)` на любом слитом `MAIN_CI_RECOVERY` PR.
2. **Мост и бриф (`scripts/sovereign_host_bridge.py`, `GitHubPullRequestService:797`):** передавать промпт через `stdin` (`stream-json`) без обрезки `110KB`, выполнить `systemctl restart eneik-sovereign-bridge.service`, матчить тесты по `fileName || entry.getKey()`.
3. **Заслоны + живое закрытие:** тесты в Docker Maven (`-m 2g`) + `DennettAutonomyFalsificationTest`, пересборка `backend`, ссылка на **слитый** `MAIN_CI_RECOVERY` PR и зелёный `main` CI run ID `eneikdru/eneik-factory-v2` в `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк).
4. **Формат отчёта L2 (`docs/reports/PROGRAMMER_STATE.md`, `<= 20` строк):** обязательно указать (а) модель и время старта фактического такта (`Claude Sonnet 5.5 (Medium)`, `PID`), (б) каким именно путём сохранена родословная `MAIN_CI_RECOVERY` (`W_slice.originWishlistId` / `tocConstraintRef`), (в) `MAIN_CI_RECOVERY` PR номер + `merged=true`, (г) `check-run` ветки `main` = `success` с ID прогона. Запрещено закрывать `WO #61` без (в) и (г).

