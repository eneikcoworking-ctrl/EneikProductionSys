# STATUS: ACTIVE_AUTONOMOUS_WORK_ORDER — WO #28 (P0: Запрет `git add -f .` и исключение `target/` в `GitWorktreeExecutionManager.commit`)

- **Время обновления L1:** `2026-11-30 06:08 UTC` (автономный 2-часовой патруль `wake_l1_diagnose`; `HEAD = 92347fba`).
- **Ресурсы хоста и здоровье рантайма:** диск `/` = `70%` (`11G` avail; `docker builder/image prune -f` = `0B` — держать на контроле < 70%), RAM = `824Mi` avail; `eneikproductionsys-backend-1` (`Up ~1h`), `judgment-proxy` / `ml` = `healthy`.
- **Эмпирическая диагностика L1 (Анти-зеркало Витгенштейна, логи за 2ч):**
  - **P0-блокер конвейера (`123/123` PR отклонены `Sovereign Judgment Reviewer`, `0` одобрено):** `GitWorktreeExecutionManager.commit` (строка 493) после прогона Maven (`LocalVerificationRunner`) выполняет **`git add -f .`**, принудительно коммитя сборочные артефакты `target/` (`*.class`, `target/maven-status/`, `target/classes/...`) во все PR.
  - **Каскад:** 100% отказов ревью → `failed=227` → `BranchGarbageCollectorService` закрывает >100 PR → `AutoMergeService` выжигает GitHub API rate limit (`91x`) и тормозит `AUTOMERGE_PROCESSING` (`135–148s`, `runtime_stall: 189x`), `eneik-factory-v2` застрял на `done=6`.
- **Активный наряд L2 (строго 1 механизм, см. `docs/reports/PROGRAMMER_DIRECTIVES.md §30`):**
  - [ ] **P0 WO #28 (Механизм №30, `D006`/`D013`/`D008`):** убрать `git add -f .` в `GitWorktreeExecutionManager.commit`, внедрить детерминированное исключение сборочных артефактов (`target/`, `node_modules/`, `build/`, `__pycache__/`, `*.class` и др.) даже в greenfield-репозиториях без `.gitignore`, закрыть тестами-заслонами (`Gate 28-1..28-4`, без префиксов `Gate` в именах методов), пересобрать `backend` и подтвердить в живых логах `0` отказов ревью по `target/` на новых PR.
- **Очередь кандидатов после WO #28 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope` (`POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`, `154x` — ложная блокировка greenfield Java+Python задач с `scripts/*.py` → `7 blocked`).
  2. `DeepSeekWorktreeExecutionEngine.dispatch:287` (`Search block not found`, `231x` — обернуть `applyPatches` в рефлексивный ретрай `Multiple Drafts`).
  3. `OpsAuditorService`: дедупликация префикса `Recovery:` (`TITLE VARCHAR(80)` overflow).
- **Принятые ранее такты:** WO #17..#27 + #27-HOTFIX (Механизмы №19..29) закрыты и приняты L1 (`AESTHETIC_PASS`).
