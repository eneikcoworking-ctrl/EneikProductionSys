# STATUS: ACTIVE — ФАБРИКА ЗАПУЩЕНА ПО ДИРЕКТИВЕ ОПЕРАТОРА (2026-12-02 15:57 UTC)

- **Разморозка и запуск (`2026-12-02 15:57 UTC`):**
  - Удалён флаг `/etc/eneik/FACTORY_FROZEN`.
  - Проект `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) переведён в `status=active` (`ACTIVE`) через `POST /api/projects/.../activate` (HTTP 200).
  - Включены и запущены юниты: `eneik-autonomous-factory.service` (`active/enabled`), `eneik-l1-patrol.timer` (`active/enabled`), `eneik-factory-watchdog.timer` (`active/enabled`), `eneik-sovereign-bridge.service` (`active/enabled`).
- **Каскад моделей воркеров (`sovereign_host_bridge.py`):**
  - Внедрён единый с философом слабый-первый AGY-каскад `select_agy_models`: `Gemini 4 Hydrogen (Medium) -> Gemini 4 Neon (Medium)` (при `attempt >= 2` / `escalate=True`: `Gemini 4 Neon (High) -> Gemini 4 Carbon (Medium)`).
  - DeepSeek-путь воркеров также стартует со слабой модели (`deepseek-flash -> deepseek-v4-pro`, баланс DeepSeek `$7.80`).
  - Заслон `scripts/test_model_policy_and_budget.py`: **`12/12 OK`**.
- **Следующий шаг:** штатный автономный цикл `eneik-autonomous-factory.service` + восстановление `main` продукта `eneik-factory-v2` по WO #37.
