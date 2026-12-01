# Учёт затрат в токенах — 2026-12-01

**Директива Оператора:** «Всё считаем только в токенах теперь. Считаем только реальные затраты токенов.»
**Исполнитель:** L1 Философ (менеджер-архитектор). **Статус:** внедрено, 12/12 заслон-тестов green.

## 1. Что было не так

Учёт LLM-расхода вёлся в **оценочных долларах** (`deepseek_usd_est`) и этот же оценочный доллар
был одновременно **гейтом** бюджета:

- `scripts/eneik_budget_guard.py: can_use_deepseek()` блокировал работу по `deepseek_daily_usd` (1.50 USD),
  сравнивая его с локальной оценкой, а не с фактом API;
- `ops_llm_budget.py: reserve/settle_deepseek()` резервировал USD по **байтам payload** и только при
  наличии `usage` заменял резерв фактической стоимостью;
- PWA-виджет и `relay_efficiency_ledger` показывали «$ (оценка)».

Отсюда два класса ошибок: (а) оценка ≠ факт (учёт пульта 0.08 USD против реального расхода ≈ 0.06 USD),
(б) лимит жил в ENV-переменной юнита, то есть **менялся без директивы** (инцидент 10.00 USD).
Дополнительно в `can_use_deepseek()` был латентный `NameError` (`cached_bal` использовался до присваивания) —
он срабатывал именно в ветке превышения USD-лимита.

## 2. Что стало: единственная единица — токены

| Слой | Файл | Изменение |
|---|---|---|
| Реестр бюджета | `scripts/eneik_budget_guard.py` | `deepseek_tokens{cache_hit,cache_miss,completion,total}`, `deepseek_tokens_by_model`, `deepseek_tokens_by_source`; `record_deepseek_usage() -> int (токены)` |
| Гейт | там же | `deepseek_daily_tokens` (default 4 000 000/сут), `deepseek_turn_max_tokens` (400 000/сообщение), `DEEPSEEK_DAILY_TOKENS_HARD_CAP = 40 000 000` |
| Миграция состояния | там же | нормализация старых `eneik_budget.json` в токенную схему; **исторические USD не пересчитываются в токены** (не подделываем факты) |
| Пульт (чат-агент) | `/opt/sovereign-ops/ops_llm_budget.py`, `server.py` | `estimate_deepseek_tokens()` (байты payload + фрейминг + потолок ответа), `reserve_deepseek(..., turn_tokens)`, `settle_deepseek()` списывает **факт `usage`**, возвращает токены |
| Мост воркеров | `scripts/sovereign_host_bridge.py` | `/budget/deepseek/record` отвечает `{"recorded_tokens": N, "unit": "tokens"}`; `/can-use` принимает `estimated_tokens`, legacy `estimated_usd` конвертируется по ставке uncached-input $0.27/1M (Фабрика 1.0 не требует пересборки) |
| Шлюз агентов | `/opt/sovereign-ops/agent_gateway.py` | pre-flight по токенам (8 000), месячная квота профилей уже токенная |
| Приборы | `/opt/sovereign-ops/widgets_data.py`, `scripts/relay_efficiency_ledger.py` | `tokens_today`, `daily_limit_tokens`, `tokens_by_model/source`, KPI «токенов на такт» |
| CLI | `python3 scripts/eneik_budget_guard.py tokens` | сводка токенов за день |

## 3. Что осталось в USD и почему это не учёт

- `deepseek_balance_floor_usd` (0.20) и кэш проверки баланса — **физический стоп-кран**: так выглядит
  отказ API по балансу, а не метрика расхода. Без него «токены» ничего не говорят о том, что аккаунт пуст.
- `deepseek_usd_ref` — **справочное зеркало** по официальным ставкам ($/1M), заполняется, но **ни один гейт
  его не читает**. Нужно только для чтения глазами.

## 4. Фальсификация (что именно проверено тестами)

| Тест | Проверяемое утверждение |
|---|---|
| `test_deepseek_token_usage_breakdown_is_the_only_budget_unit` | из `usage` считаются именно токены (10 500), разбивка по классам/модели/источнику; legacy `total_tokens` не занижается |
| `test_token_daily_limit_blocks_and_usd_env_has_no_power` | при лимите 1 000 токенов гейт блокирует; **подъём USD-лимита до 10 000 $ не открывает гейт** |
| `test_daily_token_hard_cap_cannot_be_raised_by_env` | ENV `ENEIK_DEEPSEEK_DAILY_TOKENS=999999999999` не пробивает потолок 40M |
| `test_turn_token_cap_in_ops_budget_module` | per-message cap и settle в токенах (резерв 1 000 → факт 400 списан) |
| `test_bridge_deepseek_budget.py` | HTTP-мост отдаёт `recorded_tokens=10500`, `unit=tokens` |

Итог: `scripts/test_model_policy_and_budget.py` — **12 passed**; `scripts/test_bridge_deepseek_budget.py` — **1 passed**.

## 5. Живые данные после переключения

```
day 2026-12-01
limits tokens: 4000000  turn: 400000
can_use(32000) -> (True, 'ok')
unit=/etc/systemd/system/sovereign-ops.service: ENEIK_DEEPSEEK_DAILY_TOKENS=4000000, ENEIK_DEEPSEEK_TURN_MAX_TOKENS=400000
                              ENEIK_DEEPSEEK_DAILY_USD — закомментирован (инертен)
eneik-sovereign-bridge: active, /health 200, /budget/deepseek/can-use?estimated_tokens=32000 -> allowed
```

**Честная оговорка:** счётчик токенов за 2026-12-01 стартует с нуля с момента переключения —
исторические вызовы (149 вызовов за день) записаны в старой USD-схеме, а токенных логов по ним нет.
Со следующего вызова учёт идёт по фактическому `usage` из ответа API (без оценок).

## 6. Следующий шаг (не синекура, а необходимость)

Фабричный Java-роутер (`DeepSeekBudgetGuardClient`) шлёт `estimated_usd` — мост это принимает, но
честнее передавать `estimated_tokens` (длина промпта известна до вызова). Это делается одним коммитом
в Фабрике 1.0 и **не требует остановки конвейера** — обратная совместимость сохранена.
