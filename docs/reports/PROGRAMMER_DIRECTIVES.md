# НАРЯД L1 → L2: WO #13–#14 (ОБНОВЛЕНО С ФОРЕНЗИКОЙ И КОНТРАКТАМИ: 2026-11-25 13:05 UTC)
**Основание:** директива Оператора 2026-11-25 11:55 UTC: «Джулсы полностью убрать из цепочки. Вишлисты для замороженных проектов накапливать и при разморозке — группировать и обобщать. Остальное пока не трогать.»
**Полная диагностика L1 и карта ответственных механизмов:** [INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md](INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md)  
**Детальные спецификации, контракты, миграции `V147`/`V148` и заслоны-тесты:** см. **§15 (Такт 1 — WO #13 / Механизм №15)** и **§16 (Такт 2 — WO #14 / Механизм №16)** в конце этого документа.
**Правило (`GEMINI.md §0–§1`):** строго **один механизм за такт** (сначала §15, затем §16); на каждый такт — попперовский тест-заслон в Docker Maven (`-m 2g`), сохранение `100% green` `DennettAutonomyFalsificationTest`, пересборка `eneikproductionsys-backend-1`, живая проверка, семантический коммит и отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`. Ручных правок продуктов нет.

- [x] **Такт 1 — WO #13 (Механизм №15, §15 ниже, `D013`/`D006`/`D003`):** полное исключение Google Jules из цепочки исполнения + `V147` — **ПРИНЯТО L1 (`1c408a66`, 2026-11-25 14:32 UTC)**.
- [x] **Такт 2 — WO #14 (Механизм №16, §16 ниже, `D010`/`D012`/`D002`):** накопление вишлистов замороженных проектов (`deferred_frozen`, разрешить `ADD_WISHLIST` для `frozen` без открытия `isOperational`) + `V148` + `FrozenWishlistConsolidationService` при разморозке (`activateProject` / `executeOrchestrate`) с lineage (`merged_into_wishlist_id`, `consolidated_from_ids`), явной детекцией конфликтов и идемпотентностью — **ПРИНЯТО L1 (`06dac76e`, 2026-11-25 15:36 UTC)**.
- **Вне наряда (НЕ ТРОГАТЬ):** порядок `DeepSeek → LOCAL_AGY`, ОС-профили `remotecli3..10`, потерю отклонённых вишлистов `00:50 UTC`, исторические строки `jules_sessions`/`accounts`, 3 существующих `pending`-вишлиста `knowledge-base-crie` вручную, ресурсные настройки.

---

# ИМПЕРАТИВНЫЙ НАРЯД ДЛЯ L2 (ИНЖЕНЕР): ВЕРХОВЕНСТВО КЛИЕНТСКОЙ ЦЕННОСТИ И КОНТУР КОГНИТИВНОЙ ОЧИСТКИ (COGNITIVE FLUSH)
**Дата:** 2026-10-27 07:05 UTC+4 (03:05 UTC)  
**От:** Оператор Дмитрий Ефремов & Архитектурный контур Antigravity / Менеджер-философ (L1)  
**Адресат:** Ведущий инженер фабрики (L2)  
**Статус:** ОБЯЗЫВАЮЩАЯ ДИРЕКТИВА АВТОНОМИИ (PRIORITY #1)

---

## 1. ФУНДАМЕНТАЛЬНЫЙ ПРИНЦИП: ЭЛИМИНАЦИЯ КАРТЕЗИАНСКОГО ТЕАТРА И ПРИЗРАКА В МАШИНЕ
Вся фабрика строится строго на материализме и теории сознания Деннетта, Кларка и Хёрли.
Категорически запрещено создавать искусственные надстройки («призрак в машине»), которые пытаются вручную зарегулировать конвейер и замораживают задачи. Система обязана работать как естественный самосогласованный кибернетический контур.

---

## 2. МЕХАНИЗМ №1: БЕЗУСЛОВНЫЙ ПРИОРИТЕТ КЛИЕНТСКОЙ ЦЕННОСТИ (TOC CLIENT VALUE PRIMACY)

### 2.1. Инвариант деонтического превосходства (`D006: CLIENT_VALUE_DOMINANCE`)
* **Суть дефекта прошлого:** Из 110 задач проекта 62% были рождены дизайн-ролью на полировку мокапа (`mockup.html`), который даже не поставлялся клиенту. Пул Jules сжигал ресурсы на внутреннюю бюрократию, а задачи ТЗ клиента мертво стояли в очереди.
* **Требование к L2 в `JulesDispatchService` и `ProjectFlowService`:**
  1. **Приоритет магистрали (Priority Preemption):** Задачи источника `WishlistSource.client` обладают абсолютным квантовым приоритетом. Пока в очереди есть хотя бы одна продуктовая задача ТЗ клиента, 100% свободных слотов пула Jules (из 7 доступных) выделяются исключительно под продуктовый код (`src/main`, `src/components`).
  2. **TOC-квота на ролевые задачи (Kaizen Throttling):** Задачи источника `WishlistSource.role` (дизайн-полировка, мета-ревью) классифицируются как фоновый кайдзен. На них разрешено тратить **не более 1 слота пула**, и только при абсолютно пустой клиентской очереди.
  3. **Запрет самопорождения на ветке `APPROVED`:** В `processDesignVerdict()` при `status == APPROVED` категорически **запретить** создание новых `WishlistEntity` по консернам. Консерны одобренного дизайна фиксируются как информационные заметки, но не превращаются в блокирующие задачи.

---

## 3. МЕХАНИЗМ №2: КОНТУР КОГНИТИВНОЙ ОЧИСТКИ (COGNITIVE FLUSH / ATTENTION HYGIENE)

Оператор Дмитрий Ефремов утвердил внедрение механизма «когнитивной очистки» — сброса всего мусора и шума, который отвлекает агентов и рассеивает их контекстное внимание.

### 3.1. Три уровня когнитивной очистки:

#### Уровень 1: Сброс контекстного шума в промптах агентов (Prompt Tabula Rasa)
* **Проблема:** При повторных попытках решения задачи (retry) агент часто получает накопленную историю прошлых ошибок, логи сбоев и споры с оркестратором. Агент начинает «галлюцинировать вокруг ошибки», а не решать задачу.
* **Решение:** При перезапуске сессии контур когнитивной очистки производит **Prompt Flush**:
  - Стирается весь шлейф предыдущих диалоговых реплик и оправданий.
  - Агенту передается кристально чистый контекст: **Атомарная цель (Atomic Goal) + Критерии приемки (DoD) + Актуальный diff ветки `origin/main`**.
  - Никакого когнитивного мусора из прошлых итераций.

#### Уровень 2: Сброс файлового мусора (Workspace Hygiene Flush)
* **Проблема:** Генерация локальных отчетов (`playwright-report`, `coverage`, `test-results`, `node_modules`, `.next`) засоряет рабочую директорию. Агент делает `git status`, пугается сотен сгенерированных файлов, коммитит их и попадает в бан гигиены репозитория.
* **Решение:** Перед запуском сессии агента и сразу после ее завершения запускается автоматический хук очистки:
  `git clean -fdX --exclude=!node_modules` (или целевое удаление временных отчетов). В рабочей области агента не должно быть ни одного отвлекающего временного артефакта.

#### Уровень 3: Сброс сессионного шума (Zombie & Dormant Review Flush)
* **Проблема:** 24 задачи fallback-ревью висели в очереди на проверку PR, которые уже были смерджены часами ранее.
* **Решение:** Механизм **Cascading Terminal Flush**:
  - Как только продуктовая фича смерджена в `main` и подтверждена системным тестом, все сопутствующие вспомогательные задачи ревью, запросы мнений и драфты вишлистов мгновенно аннулируются (`FLUSHED_AS_SUPERSEDED`).
  - Система не тратит ни секунды внимания агентов на то, что уже потеряло актуальность.



## 4. МЕХАНИЗМ №3: ЭТАП ОЧИСТКИ ДИЗАЙНА ОТ ВИЗУАЛЬНОГО ШУМА (VISUAL NOISE DETOXIFICATION GATE)

Оператор Дмитрий Ефремов ввел категорический запрет на псевдотехнический и декоративный визуальный мусор:

### 4.1. Деонтический гейт BARCAN-TAG-11 (CLIENT-PERCEPTION & SENSORY PURITY):
* **КАТЕГОРИЧЕСКИ ЗАПРЕЩЕНО (Forbidden):**
  1. **Псевдотехнические надписи на фото/портретах:** Запрет любых характеристик оптики (LEICA, 50MM, f/1.4), ISO, фейковых GPS-координат, псевдостатусов (STATUS: ACTIVE, SYS.01), технических городов и дат на медиа-контенте.
  2. **Искажающие монохромные фильтры:** Запрет на агрессивную постобработку студийных портретов (grayscale, contrast-125). Человек должен подаваться естественно и аутентично.
  3. **Псевдофутуристический декор:** Запрет на декоративные видоискатели, фальшивые угловые скобки (corner brackets), рамки со штрих-пунктиром вокруг живых фотографий.
  4. **Фальшивая пульсация:** Запрет на nimate-pulse, если элемент не отображает реальный физический процесс (например, активный аудиострим).
* **ОБЯЗАТЕЛЬНО (Obligatory):**
  1. Чистая пространственная архитектура (Bauhaus / Mies van der Rohe).
  2. Достоинство студийного портрета: лаконичный контейнер (
rounded-2xl, чистая микро-граница, естественная мягкая глубина).
  3. Типографическая выразительность и функциональный минимализм.

### 4.2. Место в конвейере Stitch Design Workflow:
В docs/STITCH_DESIGN_WORKFLOW.md закрепляется **Шаг 2.5: Visual Noise Detoxification**. Макет Stitch не допускается к декомпозиции на Svelte-компоненты Джулсами, пока автоматический фильтр или ревьюер не вычистит псевдотехнические плашки и фильтры.

---

## 5. МЕХАНИЗМ №4: СОБСТВЕННЫЙ СУВЕРЕННЫЙ ДИЗАЙН-АГЕНТ ФАБРИКИ (SOVEREIGN MULTIMODAL DESIGN SYNTHESIZER)

Оператор Дмитрий Ефремов дал прямое обязывающее указание: **построить собственного дизайн-агента без платного Stitch силами самой Фабрики**. Фабрика обязана быть полностью автономной и генерировать UI/UX мирового уровня (Stripe, Linear, Apple, Vercel, Swiss Bauhaus) для любых продуктов с нулевыми затратами на внешние API.

### 5.1. Архитектурная отвязка от StitchClient в `DesignAssetService.java`:
- При запросе `requireImplementableHtml == true` и отсутствии/отключении `stitch_api_key`, `DesignAssetService` **запрещено** выбрасывать `DesignAssetResult.unavailable(...)`, загоняя конвейер в бесконечный retry.
- Вызов автоматически маршрутизируется во встроенный механизм Фабрики: **`SovereignDesignSynthesisService`**.

### 5.2. Инварианты Суверенного Дизайн-Агента:
1. **Domain-Aware Art Direction (4 архетипа продукта):**
   - **DevTools / SaaS (Linear, Vercel):** Интерактивная консоль/код, архитектурные схемы, плотная матричная сетка, моноширинные акценты. Без портретов людей.
   - **FinTech / Enterprise (Stripe, Mercury):** Высокоточные субпиксельные финансовые поверхности, микро-границы `border-white/[0.07]`, строгие таблицы.
   - **Founder / Editorial (McKinsey, Monocle):** Журнальная асимметрия, мощная типографика `clamp(...)`. Фото основателя/клиента используются **ТОЛЬКО ЕСЛИ** предоставлены в ТЗ (`assets/`). Если фото нет — не выдумывать.
   - **Consumer / Hardware (Apple, Teenage Engineering):** Продукт как главный герой, тактильные микро-контроллеры, минимализм.
2. **Тотальный Anti-Slop фильтр (Deontic Forbidden):**
   - Запрещены фиолетово-синие градиенты (`from-purple-600 to-indigo-600`), размытые цветные тени.
   - Запрещен псевдотехнический мусор: параметры оптики («Leica 50mm»), выдуманные GPS, псевдостатусы `STATUS: ACTIVE`.
   - Запрещены одинаковые 3-карточные Bootstrap-сетки и синтетические AI-лица.
3. **Мультимодальный цикл визуальной доводки (Closed-Loop Vision Feedback):**
   - Синтез самодостаточного HTML5 + Tailwind CDN макета (`mockup.html`).
   - Локальный рендер в Playwright на 1440px и 375px (`has_both_screenshots`).
   - Автоматический Vision-аудит (сетка, контраст, отсутствие переполнений, соответствие токенам `E(f) >= 0.9`).
   - До 3 автоматических итераций доводки при наличии дефектов верстки.
4. **Результат:**
   - Готовый, эстетически безупречный `mockup.html`, сохраняемый в `design/approved/<version>/mockup.html` и готовый к декомпозиции Джулсами.

---

## 6. МЕХАНИЗМ №5: ЛАТЕНТНАЯ СЕМАНТИЧЕСКАЯ ПАМЯТЬ СТЭНФОРДА (STANFORD MEMORILLA LATENT SEMANTIC MEMORY SLOTS, K=16)

По прямому указанию Оператора Дмитрия Ефремова совместно с Менеджером-философом (L1) и Ведущим инженером (L2) в ядро памяти фабрики (`GeminiContextService.java`) введён двухэтапный механизм латентного семантического сжатия контекста **Memorilla** (*Memorilla: Latent Semantic Memory for LLMs*, Stanford University, `arXiv:2610.21375`):

### 6.1. Философское и математическое основание:
- **Гилберт Райл (`D002`, против комбинаторного взрыва и переполнения контекста):** Запрет на инъекцию 5–15 сырых абзацев из одного документа, которые дублируют друг друга и вытесняют ортогональные ограничения из других уставов.
- **Энди Кларк (`Extended Mind`) & Готлоб Фреге (`D009: Salva Veritate`):** Инкрементальная память логов (`indexAppendOnlyDocument`) вычисляет SHA-256 хеш каждого чанка отдельно и доиндексирует **только новые дописанные абзацы**, сохраняя 100% исторических векторов (`OBSERVER_LOG.md`, `docs/FACTORY_MECHANISMS.md`) при нулевых повторных затратах на эмбеддинги.
- **Алонзо Чёрч (`D014: ALONZO_CHERCH_17_RAG_GROUNDING_CAPSULE`):** Двухэтапный выбор $K=16$ ортогональных семантических слотов (`retrieveLatentMemorySlots`) по формуле подпространственной проекции:
  $$\text{orthogonalScore}(v_i) = \lambda \cdot \cos(v_i, q) - (1 - \lambda) \cdot \max_{s \in S} \cos(v_i, v_s), \quad \lambda = 0.65$$
  с подавлением коллинеарных клонов ($\cos(v_i, v_s) > 0.96$) и детерминированной дистилляцией каждого слота в капсулу $\le 240$ символов (`distillLatentMemoryToken`) с сохранением `sourceRef`, кодов дефектов `D001..D016` и тегов `BARCAN-TAG-`.
- **Альфред Тарский (трёхслойная стратификация):** Вызов `buildProductWorkerLatentMemoryBlock(role, query)` для суверенных продуктовых воркеров (`LOCAL_AGY` / `LocalAgyWorktreeExecutionEngine`, профили `remotecli3..remotecli10`) жестко ограничен слоем `PRODUCT_WORKER_SOURCE_TYPES` и никогда не допускает утечки `observer_log` или `factory_mechanisms` в продуктовые задачи.

---

## 7. ПОРЯДОК ВНЕДРЕНИЯ И ПРИЕМКИ ДЛЯ ИНЖЕНЕРА (L2)
1. Разработать сервисные методы и заслоны в соответствии с 5 утвержденными механизмами:
   - Механизм №1: Превосходство клиентской ценности (`TOC Client Value Dominance`).
   - Механизм №2: Контур когнитивной очистки (`Cognitive Flush`).
   - Механизм №3: Заслон детоксикации дизайна от визуального шума (`Visual Noise Elimination Gate`).
   - Механизм №4: Суверенный дизайн-агент Фабрики (`SovereignDesignSynthesisService`).
   - Механизм №5: Латентная семантическая память Стэнфорда (`Memorilla Latent Semantic Memory Slots K=16` в `GeminiContextService`).
2. Покрыть фальсификационными тестами (с проверкой невозможности повторения дедлоков `test-twenty-eighth`, сбоев генерации макетов без Stitch и коллинеарного засорения слотов памяти).
3. Зафиксировать замеры в рантайме Docker Maven 3.9.9 (`-m 2g`) без превышения лимитов памяти.
4. Доложить оператору в `docs/reports/ENGINEER_EXPLANATION_AND_PROPOSAL.md`.


---

## 8. МЕХАНИЗМ №6: СУВЕРЕННЫЙ ЦЕХ ДИЗАЙНА БЕЗ ЗАГЛУШЕК И ФИЛОСОФСКИЙ ЗАСЛОН ГОЛДМАНА (D010) ПРОТИВ СИМУЛЯКРОВ

По прямому указанию Оператора Дмитрия Ефремова («доделайте вместе с инженером и философом... будущие проекты фабрики не должны страдать детскими болезнями заглушек, а если заглушки остаются, то философский аудит должен их находить»):

### 8.1. Ликвидация заглушек в Цехе Дизайна:
1. **Генеративный синтез по брифу и Memorilla (K=16):** `DefaultSemanticLayoutSynthesizer.java` синтезирует целевой HTML5/Tailwind DOM на основе смыслового ядра брифа и $K=16$ ортогональных слотов памяти. Захардкоженный шаблон («Explore Dashboard») ликвидирован; генерируются доменные модули (Ledger, Editorial Stream, Telemetry Matrix).
2. **Реальные скриншоты PNG:** `ViewportCapture.java` и `DefaultPlaywrightVisionHarness.java` передают реальные байты снимка экрана из Playwright Chromium и растеризованного `BufferedImage` в `mockup.png` в ветку репозитория, полностью устранив прозрачную 1x1 заглушку.
3. **Честный математический замер контраста WCAG 2.1 AAA:** `DefaultVisionAuditLoop.java` производит динамический расчёт контраста по относительной яркости (`ContrastRule.calculateContrastRatio`) с порогом $\ge 7.0:1$, бутафорская проверка `data-contrast-fail` удалена.
4. **Анти-слоп палитра:** `DefaultDesignTokenCompiler.java` очищен от шаблонов `indigo/violet` во всех 9 архетипах.

### 8.2. Философский заслон Голдмана (D010) и Детектор симулякров Бодрийяра:
- Создан компонент `SimulationStubDetector.java` и тест-заслон `SimulationStubDetectorTest.java` (4/4 green).
- Заслон встроен в `LocalVerificationRunner.java`: любой воркер (`LOCAL_AGY`), чьё решение содержит 1x1 пиксели, фиктивные домены (`assets.eneik.com`), тавтологические заглушки тестов или шаблонную рыбу («Lorem ipsum», «Explore Dashboard»), немедленно блокируется с ошибкой `D010_SIMULACRA_DETECTED`.
- Проект `designer-eneik` (`ef264aea-dd30-46e2-bfac-e7e40918d5ab`) полностью принят в статус `ACCEPTED`.


---

## 9. МЕХАНИЗМ №7: ЛИКВИДАЦИЯ РАЗРЫВА ПОСТАВКИ ФРОНТЕНДА (SVELTE -> STATIC) И CI-ЗАСЛОН (2026-11-10)

По Директиве Оператора Дмитрия Ефремова от 10.11.2026 10:50 UTC (16 слотов Memorilla K=16):

### 9.1. Устранение разрыва сборки Svelte (SLOT-06, D010):
- **Проблема:** Воркеры `LOCAL_AGY` написали компонентный интерфейс в `frontend/src/App.svelte` без заглушек под реальные специальности ЦНИИЭ (31.08.36, 31.08.35, 31.08.19), но в сборочном конвейере `pom.xml` отсутствует этап транспиляции Svelte в `static/index.html`. В рантайме (:8097) отдаётся устаревший макет со статическим «пакетом из 15 документов».
- **Требование:** Внедрить в механизм фабричной сборки и верификации автоматическую компиляцию фронтенда (`frontend-maven-plugin` или сопряжённый билд-шаг в `LocalVerificationRunner`), обеспечивающий целостность поставки по `ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` (D010).

### 9.2. Разрешение блокировки BLOCKED_BY_MAIN_CI (SLOT-05, D008):
- **Проблема:** На ветке `main` продукта падают 3 теста телеметрии (`TelemetryMetricsServiceTest`, `InternalServiceTest`), из-за чего `ContinuousOrchestrationService` блокирует взятие новых задач.
- **Требование:** Реализовать контур автоматического таргетированного рекавери ветки main в оркестраторе по паттерну `KARL_POPPER_01_FALSIFICATION_HARNESS` (D008) с зелёным модульным тестом-заслоном.

---

## 10. МЕХАНИЗМ №8: НЕПРЕРЫВНАЯ АВТОНОМНАЯ ЭВОЛЮЦИЯ, ГЕНЕРАТИВНЫЙ СИНТЕЗ И ИНСТИТУЦИОНАЛЬНАЯ ЧИСТОТА (2026-11-11)

По Директиве Оператора Дмитрия Ефремова от 11.11.2026 11:00 UTC:
Ликвидировать состояние пассивного ожидания («standby-симулякр»). Фабрика обязана непрерывно и автономно совершенствовать продукт без участия человека.

### 10.1. Устранение утечки абстракций из UI (D010 Goldman):
- **Дефект:** В интерфейсе `knowledge-base-crie` присутствуют технические маркеры («DeepSeek», счетчик «1713 документов», статический баннер скачивания архива). Это разработческий шум (Leaky Abstraction), снижающий авторитет института.
- **Требование:** Очистить интерфейс от технического жаргона и названий сторонних моделей. Позиционирование строго институциональное: «Интеллектуальный консультант Учебно-методического управления ФБУН ЦНИИ Эпидемиологии Роспотребнадзора». Удалить паразитные счетчики файлов.

### 10.2. Темпоральная непрерывность диалога (D002 Invalid State):
- **Дефект:** Чат сбрасывает историю при перезагрузке страницы.
- **Требование:** Реализовать сохранение контекста сессии пользователя (LocalStorage в браузере + сессионная привязка диалога на бэкенде). Пользователь обязан иметь возможность прокручивать историю и продолжать прерванную сессию.

### 10.3. Генеративный синтез документов по запросу (D003 Contract Drift):
- **Дефект:** Статический пакет из 15 заранее заготовленных файлов («советский архив») вместо генерации под задачу.
- **Требование:** Расширить бэкенд модулем динамической генерации (`/api/generate/docx`, `/api/generate/xlsx`, `/api/generate/pdf`) по ГОСТ Р 7.0.97-2016. Модель в чате обязана уметь по запросу пользователя извлекать реквизиты и формировать готовый целевой документ (выписка, приказ, ведомость нагрузки, протокол).

### 10.4. Целевое пакетирование по намерению (D007 Teleological Action):
- **Дефект:** Кнопка «Скачать архив» на главной скачивает неизменный общий zip.
- **Требование:** Скачивание архива должно быть результатом целевого сценария в диалоге (например, «Сформировать пакет документов для аккредитации ординатуры по эпидемиологии» -> динамическая сборка целевого архива для скачивания).

### 10.5. Инвариант непрерывной автономии (D014 Perpetual Autopoiesis):
- Оркестратор фабрики (`ContinuousOrchestrationService`) и L2 инженер не имеют права останавливаться при пустой очереди. При отсутствии внешних задач контур автономного фальсификатора обязан непрерывно генерировать тесты надежности, искать контрастные дефекты UI и синтезировать эволюционные улучшения.

---

## 11. МЕХАНИЗМ №9 (URGENT WORK ORDER 2026-11-24): КАНОНИЗАЦИЯ КОНТРАКТА `SOURCE_ROLE_TAG` (D003/D008) И ЛИКВИДАЦИЯ УТЕЧЕК `HikariPool-1` / НАТИВНЫХ ПОТОКОВ (D005/D013)

**Статус:** СРОЧНЫЙ ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (`STANDBY СНЯТ`)  
**Основание:** Срочная директива Оператора от `2026-11-24 15:17:15 UTC` (`OPERATOR_DIRECTIVES.md`) и форензика L1 (`docs/reports/INCIDENT_DIAGNOSIS_2026-11-24_D003_D008_HIKARI.md`).  
**Квантование (GEMINI.md §1):** Выполнять последовательно по двум чётким квантовым шагам (Шаг A → коммит + тест, Шаг B → коммит + тест), затем пересобрать контейнер `eneikproductionsys-backend-1` и подтвердить Ступени 3–4 в живом рантайме.

### 11.1. Шаг A — Устранение `SQL Error: 22001` и закрепление канона `SOURCE_ROLE_TAG` (D003 / D008 / D002)
**Диагностированный дефект:**
- `ContinuousOrchestrationService.java:1098` передаёт `"KARL_POPPER_01_FALSIFICATION_HARNESS"` (36 символов — имя паттерна, а не роли) в `wishlist.SOURCE_ROLE_TAG VARCHAR(16)`, срывая D008 Main CI Recovery на каждом 60-секундном цикле (`d64a3b6b-667e-4cda-aa69-8a7bf42b890f`).
- `FalsificationCycleService.java:1061` передаёт comma-separated мульти-ролевые теги (`"BARCAN-TAG-01, BARCAN-TAG-06"`), которые также переполняют `VARCHAR(16)`, хотя `TechnicalLeadCompiler.doctrinePressure` явно рассчитан на список `BARCAN-TAG-XX`.

**Обязательные изменения L2:**
1. **Каноническая роль в D008 Main CI Recovery (`ContinuousOrchestrationService.java:1098`):**
   - Заменить `"KARL_POPPER_01_FALSIFICATION_HARNESS"` на канонический тег роли **`"BARCAN-TAG-06"`** (`QA Automation` / `BARCAN-TAG-06_DEONTIC-CONSISTENCY`).
   - Имя паттерна `"KARL_POPPER_01_FALSIFICATION_HARNESS"` сохранить в `content` и `dod`, а `"MAIN_CI_RECOVERY"` — в `tocConstraintRef`.
2. **Миграция схемы БД (`src/main/resources/db/migration/V146__widen_wishlist_source_role_tag.sql`):**
   - `ALTER TABLE wishlist ALTER COLUMN source_role_tag VARCHAR(128);`
   - В `WishlistEntity.java:21` обновить аннотацию: `@Column(name = "source_role_tag", length = 128)`.
   - Колонку `wishlist_items.source_role_tag VARCHAR(16)` с FK на `roles(tag)` НЕ ослаблять.
3. **Единый валидатор контракта `SOURCE_ROLE_TAG` (Charter Invariant 10 / `RIGID_API_REFERENT` D003):**
   - Ввести централизованную проверку/нормализацию (например, статический метод `WishlistEntity.validateCanonicalSourceRoleTag(String)` или `@PrePersist`/`@PreUpdate` + вызов в `ProjectFlowService`/конструкторе):
     - Допустимо `null` (для `source == client`), либо один или несколько comma-separated канонических тегов формата `BARCAN-TAG-(0[0-9]|1[0-2])` общей длиной `<= 128`.
     - Любая попытка записать имя паттерна (`KARL_POPPER_...`) или строку длиннее 128 символов немедленно отвергается `IllegalArgumentException` до SQL-слоя.
4. **Тесты-заслоны (Поппер D008, Docker Maven `-m 2g`):**
   - Интеграционный тест на реальной H2 с Flyway-миграциями (`V1..V146`): воспроизвести полный вызов `ContinuousOrchestrationService.recoverFailingMainCi(...)` и подтвердить успешную вставку `MAIN_CI_RECOVERY` wishlist с `source_role_tag = "BARCAN-TAG-06"` (0 ошибок `SQL 22001`).
   - Тест на мульти-ролевой `source_role_tag` (`"BARCAN-TAG-01, BARCAN-TAG-06, BARCAN-TAG-08"` — успешно сохраняется и корректно оценивается `TechnicalLeadCompiler.doctrinePressure`).
   - Фальсификационный тест: попытка записать `"KARL_POPPER_01_FALSIFICATION_HARNESS"` или >128 символов в `source_role_tag` детерминированно падает на входном контракте.
   - Подтвердить зелёный прогон `FlywayMigrationValidationTest` и `ContinuousOrchestrationServiceTest`.

### 11.2. Шаг B — Устранение коренных причин утечек `HikariPool-1` и OOM нативных потоков (D005 / D010 / D013)
**Диагностированные дефекты (из `data/logs/backend.log.2026-11-20..24*`):**
1. **OOM нативных потоков → смерть `HikariPool.addBagItem` (`122x` `2026-11-20T15:54:00Z`):**
   - `ProjectFlowService.java:2288` создаёт `HttpClient.newBuilder()...build()` внутри метода на каждый вызов (утечка `SelectorManager` и worker-потоков).
   - `DefaultPlaywrightVisionHarness.java:64` использует неограниченный `Executors.newCachedThreadPool(...)`.
   - `LocalAgyCliClient.java:270–271` спавнит сырые `new Thread(...)` на каждый вызов CLI.
2. **Хронические длинные транзакции (>30 с `Connection leak detection`):**
   - `ClientDeliverableReadinessService.deleteValuelessEpics()` (`20x` утечек — одна `@Transactional` на цикл по всем проектам).
   - `TrustSnapshotService.captureAndBackfillSnapshots()` (`9x` утечек — одна `@Transactional` на `operationalTruthService.build` + `backfillResolvedOutcomes`).
   - `ProcessControlService.recomputeForProject(...)` (`6x` утечек — N+1 `findByFeatureId` в цикле, строки 164–167).
   - `AutoMergeService.executeMerge(...)` (`@Transactional`, строка 1056) — держит JDBC-соединение открытым на время синхронных GitHub API запросов (`fetchPullRequestByNumber`, `mergeableState`, `pullRequestChecks`, `PUT /merge`, `handleMergeConflict`), провоцируя `STALL_BOTTLENECK` на `AUTOMERGE_PROCESSING` (`818x`).
   - `spring.jpa.open-in-view` не выключен явно (`application.properties`), удерживая соединения на длительность HTTP-запросов.

**Обязательные изменения L2:**
1. **Запрет сетевого I/O внутри `@Transactional` в `AutoMergeService.executeMerge`:**
   - Снять `@Transactional` с `executeMerge` (которая вызывает GitHub API); выделить короткие БД-транзакции (через `TransactionTemplate` или проксируемые короткие методы) строго на чтение состояния до HTTP-вызова и фиксацию результата после HTTP-вызова.
2. **Декомпозиция длинных батч-транзакций (исключить `Connection leak detection` >30 с):**
   - `ClientDeliverableReadinessService.deleteValuelessEpics()`: снять `@Transactional` с внешнего `@Scheduled`-метода; выполнять чтение/диагностику и запись короткими транзакциями per-project / per-unit (без удержания одного соединения на весь цикл).
   - `TrustSnapshotService.captureAndBackfillSnapshots()`: снять `@Transactional` с внешнего `@Scheduled`-метода; вычислять `operationalTruthService.build(projectId)` вне долгой write-транзакции и сохранять снапшот / переходы инвариантов короткой транзакцией.
   - `ProcessControlService.acquireEvidencePacket(...)` (строки 164–167): устранить N+1 (`findByFeatureId` в цикле → батч-выборка `findByFeatureIdIn(allFeatureIds)`) и ограничить транзакцию строго сохранением снапшотов.
   - `src/main/resources/application.properties`: явно установить `spring.jpa.open-in-view=false` (проверив отсутствие `LazyInitializationException` в контроллерах/тестах).
3. **Устранение утечек нативных потоков (D005 Buchak Tail Risk Block):**
   - `ProjectFlowService.java:2288`: заменить per-call `HttpClient.newBuilder()...build()` на единый `private final HttpClient sharedHttpClient` (поле бина, как в `AutoMergeService:49`).
   - `DefaultPlaywrightVisionHarness.java:64`: заменить `Executors.newCachedThreadPool` на ограниченный пул (например, `Executors.newFixedThreadPool(4, ...)` с daemon-потоками и `@PreDestroy` shutdown).
   - `LocalAgyCliClient.java:270–271`: перевести чтение stdout/stderr на ограниченный daemon `ExecutorService` вместо неограниченного `new Thread(...)`.
4. **Тесты-заслоны (Поппер D008 + Голдман D010 + Бучак D005, Docker Maven `-m 2g`):**
   - Модульные/интеграционные тесты, подтверждающие:
     - `AutoMergeService.executeMerge` НЕ держит открытую DB-транзакцию во время вызова `GitHubPullRequestService` / `sendGitHub` (`TransactionSynchronizationManager.isActualTransactionActive() == false` в момент сетевого вызова).
     - `ClientDeliverableReadinessService.deleteValuelessEpics` и `TrustSnapshotService.captureAndBackfillSnapshots` не открывают монолитную внешнюю транзакцию на весь `@Scheduled`-проход.
     - `ProcessControlService` использует батч-выборку вместо N+1 `findByFeatureId`.
     - Зелёный прогон затронутых сьютов (`AutoMergeServiceTest`, `ClientDeliverableReadinessServiceTest`, `ProcessControlServiceTest`, `ProjectFlowServiceTest`, `ContinuousOrchestrationServiceTest`, `FlywayMigrationValidationTest`).

### 11.3. Доведение до 100% в живом рантайме (Ступени 3–4) и приёмка L1
1. Пересобрать и перезапустить контейнер `eneikproductionsys-backend-1` (`docker compose up -d --build backend`) с чистым graceful shutdown H2 (`stop_grace_period: 90s`).
2. Проверить в живых логах `eneikproductionsys-backend-1` минимум за 3 последовательных цикла оркестрации + 1 часовой тик `:20` / `:42`:
   - `0` ошибок `SQL Error: 22001` / `SOURCE_ROLE_TAG` (D008 Main CI Recovery создаёт/подхватывает `MAIN_CI_RECOVERY` wishlist без падения).
   - `0` записей `Connection leak detection triggered` и `0` `HikariPool-1 - Connection is not available`.
   - `0` ошибок `unable to create native thread`; стабильный `Threads` и `VmRSS` в `/proc/1/status`.
3. Очистить/проверить ротацию зависших `data/logs/backend.log.*.tmp`, вернув диск `/` ниже `< 70%`.
4. Зафиксировать доказательные замеры (SHA коммитов, результаты Docker Maven, живую телеметрию контейнера) в `docs/reports/PROGRAMMER_STATE.md`.

---

## 12. МЕХАНИЗМЫ №10–12 (P0 WORK ORDER #10 ОТ 2026-11-24 — ПЕРЕХОД НА DEEPSEEK: ПАРСЕР JSON, АНТИ-ЦИКЛ CPU/BACKOFF, JUDGMENT-PROXY)

**Статус:** P0 ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (`STANDBY СНЯТ`)  
**Основание:** Срочная P0-директива Оператора от `2026-11-24 19:46:00 UTC` (`OPERATOR_DIRECTIVES.md`) и форензика L1 (`docs/reports/INCIDENT_DIAGNOSIS_2026-11-24_DEEPSEEK_P0.md`).  
**Жёсткий регламент квантования (GEMINI.md §0–§1):**
- Выполнять **строго последовательно: сначала п.1, затем п.2, затем п.3** — ровно **один механизм за такт**.
- На каждый шаг обязателен воспроизводимый **попперовский тест-заслон** (`mvn test -Dtest=...` в Docker Maven `-m 2g` для Java и `node --test` для `judgment-proxy`), семантический коммит в фабрику и отчёт в `docs/reports/PROGRAMMER_STATE.md`.
- **Категорический запрет:** никаких ручных правок репозитория продукта (`knowledge-base-crie` и др.).

### 12.1. Такт 1 — P0 #1 (`D003 Contract Drift` / `D008 Popper`): Санитайзер `CTRL-CHAR` в `DeepSeekPatchParser` (Механизм №10)
**Диагностированный дефект:**
- `DeepSeekPatchParser.parse` (`DeepSeekPatchParser.java:55,117`, вызывается из `LocalAgyOutputParser.java:42` и `DeepSeekApiClient.java:185`) падает с `JsonParseException: Illegal unquoted character ((CTRL-CHAR, code 10))` (`10x` за 2ч / `5x` за 3ч в текущем контейнере), когда модель выводит сырой перенос строки / табуляцию внутри строковых литералов JSON (`"content"`, `"search"`, `"replace"`, `"rationale"`).

**Обязательные изменения L2:**
1. В `src/main/java/com/eneik/production/services/worker/deepseek/DeepSeekPatchParser.java`:
   - Добавить детерминированный state-machine метод `sanitizeJsonControlChars(String rawJson)` (вызывается строго после `extractJson(jsonContent)` и до `objectMapper.readTree(...)`), отслеживающий состояния `inString` и `escaped`:
     - Внутри JSON-строковых литералов (`inString == true`): экранировать сырые `\n` (`0x0A`) → `\\n`, `\r` (`0x0D`) → `\\r`, `\t` (`0x09`) → `\\t`, `\b` (`0x08`) → `\\b`, `\f` (`0x0C`) → `\\f`, прочие `< 0x20` → `\u00XX`.
     - Вне строковых литералов (`!inString`): символы форматирования не изменять.
     - Сохранять нетронутыми уже валидные escape-последовательности (`\"`, `\\`, `\n`, `\t`, `\uXXXX`) — обеспечить строгую идемпотентность на валидном JSON.
   - Убедиться, что `LocalAgyOutputParser.parse` проходит через этот же единый санитайзер без дублирования логики.
   - Сохранить 100% действие `checkAntiTruncation` (`LazyTruncationDetectedException`, D008) после санитаризации.
2. **Тест-заслон (Docker Maven `-m 2g`):**
   - Создать `src/test/java/com/eneik/production/services/worker/deepseek/DeepSeekPatchParserTest.java` (и расширить `LocalAgyOutputParserTest.java`):
     - Воспроизвести реальный падающий ответ с неэкранированным `LF (code 10)`, `CR (code 13)`, `TAB (code 9)` внутри `"content"` и `"patch_blocks"` — убедиться, что парсер успешно извлекает многострочный код без `JsonParseException`.
     - Проверить идемпотентность на валидном JSON с `\\n`, `\"`, `\\t` (Java-код и regex внутри строк не искажаются).
     - Проверить, что `LazyTruncationDetectedException` (D008) по-прежнему срабатывает на стоп-маркер внутри многострочного санитайзированного кода.
3. Зафиксировать коммит (`fix(d003): sanitize unescaped control chars in DeepSeekPatchParser`) и обновить `docs/reports/PROGRAMMER_STATE.md`.

### 12.2. Такт 2 — P0 #2 (`D013 Runtime Drift` / `D005 Buchak` / `D008 Popper`): Ликвидация горячего цикла `130% CPU`, backoff и лимит ретраев (Механизм №11)
**Диагностированный дефект:**
- Контейнер `eneikproductionsys-backend-1` жжёт **`113–144% CPU`** (`130.3%` на замере `21:26 UTC`) при **`858–929MiB / 1GiB`** RAM (GC-трашинг: `G1 Conc#0`, `GC Thread#0/1` на вершине CPU) и накопил **`185` зомби-процессов `git`**.
- **Корень 1 (`ClaimService.java:748-756`):** `refusedSessionCreations(taskId)` считает только `jules_sessions` с `externalSessionId IS NULL`, тогда как `JulesDispatchService:717` и `LocalAgyWorktreeExecutionEngine:117` заранее задают `externalSessionId = "local-agy-..."` (и `deepseek-...`). В результате счётчик застревает на **`attempt 0/34`**, бюджет никогда не исчерпывается, а 4 задачи `knowledge-base-crie` (`a6f64e24`, `4c4837ff`, `d976d831`, `c6f75610`) каждую минуту без backoff заново создают `git worktree` и падают по квоте (`exit 3`).
- **Корень 2 (`ContinuousOrchestrationService.java:201` + `ClientDeliverableReadinessService`):** `@Scheduled(fixedRateString = "60000")` при длительности тика `70–97с` (`ORCHESTRATION_PROCESSING STALL_BOTTLENECK`, 99+ `failed=1` требований `knowledge-base-crie`, до `265` round trips `mergedReviews`) запускает следующий тик без паузы.

**Обязательные изменения L2:**
1. **`ClaimService.java` (строго монотонная вариант-функция + backoff):**
   - Исправить `refusedSessionCreations(taskId)` (и сопутствующую запись/подсчёт отказов при `releaseClaimToQueue`): учитывать неуспешные суверенные сессии (`local-agy-*`, `deepseek-*` со статусом `failed` без открытого PR), чтобы `attempt` рос на каждой неудачной попытке и упирался в лимит ретраев (`retireForExhaustedDispatchBudget`).
   - Ввести экспоненциальный backoff/cooldown на возвращаемую в очередь задачу (`2m -> 5m -> 15m -> 30m`, cap `60m`), не позволяя `ContinuousOrchestrationService`/`ProjectFlowService`/`ClaimService` брать её в работу до истечения окна backoff.
   - При отказе по квоте (`Individual quota reached` / HTTP 429) выставлять cooldown на аккаунт/провайдер через `AccountHealthService`, прекращая минутный штурм квотированного профиля.
2. **`ContinuousOrchestrationService.java` и горячие пересчёты (`knowledge-base-crie`, 99+ требований):**
   - Перевести `@Scheduled(fixedRateString = "${orchestration.rate-ms:60000}")` на `fixedDelayString` (гарантированная пауза между тиками).
   - Ограничить повторные ретраи/пересчёты неизменившихся `failed=1` требований проекта через cooldown/лимит ретраев, устранив постоянную нагрузку >100% CPU и GC-трашинг.
3. **Устранение зомби `git` (`185 Zs`):**
   - Проверить `GitWorktreeExecutionManager` на гарантированный `waitFor()`/`destroyForcibly()` дочерних процессов в `finally`.
   - Добавить `init: true` сервису `backend` в `docker-compose.yml` (активация Docker `tini` reaper).
4. **Тесты-заслоны (Docker Maven `-m 2g`):**
   - Фальсификационный тест в `ClaimServiceTest`: суверенный отказ (`local-agy-*` / `deepseek-*` с непустым `externalSessionId`) **увеличивает** счётчик отказов (не остаётся `0/N`), применяет exponential backoff (повторный claim внутри окна блокируется) и при достижении лимита выводит задачу из горячего цикла.
   - Тест `ContinuousOrchestrationServiceTest`: проверка соблюдения backoff/лимита ретраев и отсутствия бесконечной немедленной передиспетчеризации.
   - Пересобрать `eneikproductionsys-backend-1` и подтвердить в живом рантайме: падение CPU ниже `< 50%` в спокойном интервале, `0` минутных повторов `attempt 0/34`, `0` зомби `git`.
5. Зафиксировать коммит (`fix(d013,d005): bound sovereign retry loop with monotonic budget, backoff, and fixedDelay orchestration`) и обновить `docs/reports/PROGRAMMER_STATE.md`.

### 12.3. Такт 3 — P0 #3 (`D003` / `D010 Goldman` / `D008 Popper`): Переключение `judgment-proxy :8093` на DeepSeek primary с явным fallback (Механизм №12)
**Диагностированный дефект:**
- `http://127.0.0.1:8093/health` возвращает `{"ok":true,"primary":"gemini","shadowDir":"/shadow","geminiAvailable":false}`, из-за чего 100% запросов `/judge` молча обслуживаются хардкодной заглушкой `evaluateAutonomousFallback` (`ABSTAIN` / `SATISFIED` — симулякр суждения D010).

**Обязательные изменения L2:**
1. **`judgment-proxy/server.js`:**
   - Добавить поддержку DeepSeek как первичного провайдера (`JUDGMENT_PRIMARY` default `'deepseek'`, `DEEPSEEK_API_KEY`, `DEEPSEEK_BASE_URL` default `'https://api.deepseek.com'`, `DEEPSEEK_MODEL` default `'deepseek-chat'`).
   - Реализовать `callDeepSeekPrimary(payload, mode)` (`POST ${DEEPSEEK_BASE_URL}/chat/completions`, `temperature: 0.1`, таймаут 45с, `response_format: { type: 'json_object' }` в `schema`-режиме, устойчивый парсинг JSON с очисткой markdown fences и управляющих символов).
   - Выстроить явную цепочку провайдеров: `primary` (`deepseek` или `gemini` по `JUDGMENT_PRIMARY`) → второй доступный LLM-провайдер → явный fallback (`heuristic-fallback` с честным полем/логом источника, либо `UNAVAILABLE` при `JUDGMENT_ALLOW_HEURISTIC_FALLBACK=false`).
   - Обновить `GET /health`: честно возвращать `ok`, `primary`, `activeProvider`, `deepseekAvailable`, `geminiAvailable`, `fallbackChain`, `shadowDir`.
2. **`docker-compose.yml` (сервис `judgment-proxy`):**
   - Прокинуть `JUDGMENT_PRIMARY: ${JUDGMENT_PRIMARY:-deepseek}`, `DEEPSEEK_API_KEY: ${DEEPSEEK_API_KEY:-}`, `DEEPSEEK_BASE_URL: ${DEEPSEEK_BASE_URL:-https://api.deepseek.com}`, `DEEPSEEK_MODEL: ${DEEPSEEK_MODEL:-deepseek-chat}` (сохранив `GEMINI_API_KEY` как опциональный fallback).
3. **Тест-заслон (`node --test` + живой smoke):**
   - Создать `judgment-proxy/server.test.js`:
     - Проверить `/health` при `JUDGMENT_PRIMARY=deepseek` (с ключом и без ключа — честный `activeProvider` и `deepseekAvailable`).
     - Проверить `/judge` (`schema` и `text` режимы) против локального mock DeepSeek HTTP-сервера: успешный `FINDING`/`ABSTAIN`/`TEXT`, а также явный fallback при HTTP 500/429 от primary.
   - Пересобрать и перезапустить `eneikproductionsys-judgment-proxy-1` (`docker compose up -d --build judgment-proxy`), проверить `curl -s http://127.0.0.1:8093/health` (должен показывать `primary: "deepseek"`).
4. Зафиксировать коммит (`fix(d003,d010): switch judgment-proxy primary to DeepSeek with explicit fallback chain`) и обновить `docs/reports/PROGRAMMER_STATE.md`.

---

## 13. МЕХАНИЗМ №13 (P1 WORK ORDER #11 ОТ 2026-11-24 — ТАКТ 4 ПОСЛЕ ЗАКРЫТИЯ P0 #1–#3): ЧЕСТНОСТЬ PR / АНТИ-ОРФАН MIRROR (`D010`/`D003`), ТЕРМИНАЦИЯ ОТРАВЛЕННЫХ `SCOPE_INSUFFICIENT` (`D003`/`D002`) И РАЗГРАНИЧЕНИЕ UI С `AESTHETIC-MASTER` (`D006`/`D001`)

**Статус:** P1 ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (ВЫПОЛНЯТЬ СТРОГО ПОСЛЕ ЗАКРЫТИЯ И ЖИВОЙ ВЕРИФИКАЦИИ P0 #1–#3 ИЗ §12)  
**Основание:** Срочная директива Оператора от `2026-11-24 22:45:00 UTC` ([OPERATOR_DIRECTIVES.md](OPERATOR_DIRECTIVES.md)), контекст экосистемы ([ECOSYSTEM_PHILOSOPHICAL_CONTEXT.md](ECOSYSTEM_PHILOSOPHICAL_CONTEXT.md)) и форензика L1 ([INCIDENT_DIAGNOSIS_2026-11-24_DEEPSEEK_P1_AUTONOMOUS_CLOSURE.md](INCIDENT_DIAGNOSIS_2026-11-24_DEEPSEEK_P1_AUTONOMOUS_CLOSURE.md)).  
**Жёсткий регламент (`GEMINI.md` §0–§1):**
- **Сначала полностью закрыть §12 (Такты 1 → 2 → 3)** и довести их до живого рантайма.
- Затем в **Такте 4** реализовать Механизм №13 с попперовскими тестами-заслонами в Docker Maven (`-m 2g`), пересобрать `eneikproductionsys-backend-1` и подтвердить живую телеметрию.
- **Категорический запрет:** никаких ручных правок репозитория продукта (`knowledge-base-crie` и др.).

### 13.1. Подмеханизм 4A — Ликвидация ложного успеха PR (`422 no history in common with main`) и симулякра `local-repo/pulls` (`D010` Голдман + `D003` Леонелли + `D013` Сэлмон)
**Диагностированный дефект (`22:41 UTC` + живой bare-mirror `/var/lib/eneik/mirrors/knowledge-base-crie.git`):**
- `DeepSeekWorktreeExecutionEngine.java:317` при отказе `GitHubPullRequestService.createPullRequest` (HTTP 422 `no history in common with main`) молча возвращает фиктивный URL `"https://github.com/local-repo/pulls/task-" + task.getId()` и помечает задачу `COMPLETED` (`status=pr_opened`, `Belnap=TRUE`), отравляя `JulesDispatchService` (`Replaying stranded pr_opened workflow`).
- Корень 422 доказан на живом зеркале: коммит `60cdcae` ветки `worker/c6f75610-...` имеет **`parents=[]` (orphan root commit)**, т.к. `GitWorktreeExecutionManager.java:98,110` использует `--mirror` (`+refs/*:refs/*`) + конкурентный безблокировочный `git fetch origin --prune`, который **сносит локальные ветки `refs/heads/worker/*` прямо из-под активных worktree других потоков**. Кроме того, `GitWorktreeExecutionManager.push` (`line 303`) игнорирует exit code, а `DeepSeekWorktreeExecutionEngine:200-204` глотает исключения `push`.

**Обязательные изменения L2:**
1. **`DeepSeekWorktreeExecutionEngine.java`:**
   - **Полностью удалить** fallback `"https://github.com/local-repo/pulls/task-" + task.getId()`.
   - Не глотать ошибку `worktreeManager.push(...)`: неуспешный `push` обязан прерывать публикацию PR.
   - Перед открытием PR проверять, что `HEAD` ветки worktree имеет реального общего предка с `origin/<startingBranch>` (не `parents=[]`).
   - При отказе создания PR в `GitHubPullRequestService` (HTTP 422 / `no history in common with main` / пустой `Optional` / исключение):
     - Автоматически вызвать `worktreeManager.resyncMirrorWithOriginMain(task.getProject())`.
     - Пометить сессию честным статусом отказа (`status = "pr_creation_failed"` / `"closed_no_code"`, `belnapStatus = BelnapStatus.FALSE.name()`, `prUrl = null`, явный `closureReason` с кодом/причиной ошибки) и вернуть `WorkerDispatchResult.failed(...)`. **Никогда** не возвращать `COMPLETED` / `pr_opened` без реального GitHub PR URL.
   - Синхронизировать переиспользование/закрытие предсохранённой сессии из `JulesDispatchService:708-722`, чтобы при маршрутизации/fallback в `DeepSeekWorktreeExecutionEngine` не оставалось осиротевшей `running`-сессии `local-agy-*`.
2. **`GitWorktreeExecutionManager.java` (потокобезопасный bare-mirror без орфан-коммитов):**
   - Добавить per-mirror блокировку (`ConcurrentHashMap<Path, ReentrantLock>`) вокруг операций синхронизации зеркала и создания/удаления worktree.
   - Устранить снос локальных `refs/heads/worker/*`: настроить/использовать безопасный refspec `+refs/heads/*:refs/remotes/origin/*` при fetch (не запускать `--mirror` prune поверх локальных `refs/heads/worker/*`), базируя `createWorktree` от `origin/<startingBranch>` (с явным fallback на `main`).
   - Реализовать `resyncMirrorWithOriginMain(ProjectEntity project)` (force-обновление `origin/main` и `main`, при повреждении/расхождении истории — безопасная переинициализация bare-mirror) и метод `hasCommonHistoryWithBase(Path worktreePath, String baseBranch)`.
   - В `push(Path worktreePath, String branch)` проверять exit code команды `git push` и выбрасывать исключение при `exit != 0`.
3. **`GitHubPullRequestService.java` (при необходимости расширенный результат/диагностика):**
   - Обеспечить распознавание HTTP 422 (`no history in common with main` / validation failed) для детерминированного вызова `resyncMirrorWithOriginMain` в `DeepSeekWorktreeExecutionEngine`.

### 13.2. Подмеханизм 4B — Терминация отравленных задач `SCOPE_INSUFFICIENT` (`crie_*.py` в Java-репозитории) (`D003` Леонелли + `D002` Райл/Дюэм-Куайн + `D010` Голдман)
**Диагностированный дефект (`22:44–22:48 UTC`):**
- Задачи `knowledge-base-crie` (`4c4837ff`, `d976d831`, `a6f64e24`) каждую минуту возвращают `SCOPE_INSUFFICIENT: [crie_persistent_memory.py, crie_document_parser.py, crie_assistant_api.py, crie_smart_consultant.py]` в Java/Maven-репозитории, не имеют дерева файлов в промпте `DeepSeekWorktreeExecutionEngine` и бесконечно возвращаются в `TaskStatus.queued`.

**Обязательные изменения L2:**
1. **`DeepSeekWorktreeExecutionEngine.java`:**
   - Подгружать и передавать в промпт актуальное дерево файлов репозитория `worktreeManager.listRepositoryFiles(worktreePath)` (единообразно с `LocalAgyWorktreeExecutionEngine.java:141-150`).
   - При получении `ScopeStatus.SCOPE_INSUFFICIENT` классифицировать `missingFiles` относительно `repoFiles`:
     - Если отсутствующие файлы не существуют в `repoFiles` и относятся к несовместимому стеку (например, `*.py` при наличии `pom.xml` и отсутствии `*.py` в репозитории), пометить отказ явным кодом **`POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`** (сохранив `closureReason`).
2. **`ClaimService.java` и `JulesDispatchService.java`:**
   - При `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` (или при повторном `>= 2` возврате `SCOPE_INSUFFICIENT` на несуществующие в репозитории файлы) **немедленно выводить задачу из бесконечного цикла ретраев**: переводить в терминальный отказ / перекомпиляцию (`TaskStatus.blocked` с `julesDispatchStatus = "NEEDS_RECOMPILATION: POISONED_SCOPE_INSUFFICIENT..."` + запись в `DefectJournal` / `needs_human_review`, без возврата в `queued`).
   - Учитывать сессии со статусом `scope_insufficient` в монотонной вариант-функции отказов `ClaimService`.

### 13.3. Подмеханизм 4C — Граница ответственности с `aesthetic-master` (UI vs Backend/API) (`D006` Раз + `D003` Леонелли + `D001` Поточник)
**Диагностированный дефект:**
- `DesignShopOrchestrationService` продолжает запускать цикл макетов (`20261124211039-mockup`) для `knowledge-base-crie`; `LocalVerificationRunner` перезаписывает/гейтит `src/main/resources/static/index.html`; `FileScopeEnforcer` не блокирует модификацию внешне управляемого UI.

**Обязательные изменения L2 (строго на уровне конфигурируемых механизмов Фабрики, без ручных правок продукта):**
1. **`SystemSettingsService.java` (реестр внешнего владения UI):**
   - Зарегистрировать настройку Фабрики (например, `external_ui_owned_projects`, по умолчанию включающую `knowledge-base-crie`), фиксирующую, что для указанных проектов фронтенд `src/main/resources/static/index.html` эксклюзивно ведёт `aesthetic-master`, а Фабрика отвечает строго за Java 21 / Spring Boot 3 backend, SQLite (`data/agent_memory.sqlite`) и REST API (`/crie/api/chat`, `/crie/api/documents/upload`, `/crie/api/dialogues/history`, `/crie/api/catalog/search`, `/crie/api/download/...`).
2. **`FileScopeEnforcer.java` (Raz Deontic Gate D006):**
   - Для проектов с внешним владельцем UI безусловно запрещать модификацию `src/main/resources/static/index.html` (и защищённых UI-путей), даже если путь указан в `task.fileScope` или `fileScope` пуст: немедленный `rollbackWorktree` и `ExclusionaryReasonViolationException` (`EXTERNAL_UI_OWNED_BY_AESTHETIC_MASTER`).
3. **`LocalVerificationRunner.java`:**
   - Для проектов с внешним владельцем UI пропускать `compileAndSyncFrontendToStatic` и `verifyLevelOfAbstractionLock` в отношении `src/main/resources/static/index.html`, чтобы верификатор никогда не перезаписывал и не блокировал UI `aesthetic-master`.
4. **`DesignShopOrchestrationService.java`:**
   - В `tick()` пропускать проекты с внешним владельцем UI (`EXTERNAL_UI_OWNER`), полностью устраняя двойное владение UI и паразитные дизайн-ревью задачи (`c6f75610`).
5. **`DeepSeekApiClient.java` / `LocalAgyCliClient.java`:**
   - Для проектов с внешним владельцем UI добавлять в промпт явную границу ответственности (backend Java 21 / Spring Boot 3, SQLite `data/agent_memory.sqlite`, REST API `/crie/api/*`; `src/main/resources/static/index.html` — read-only / `aesthetic-master`).

### 13.4. Тесты-заслоны (Поппер D008, Docker Maven `-m 2g`) и живая приёмка L1
1. **`DeepSeekWorktreeExecutionEngineTest.java` + `GitWorktreeExecutionManagerTest.java`:**
   - **Заслон 4A-1 (D010):** при отказе `GitHubPullRequestService.createPullRequest` (`Optional.empty()` / HTTP 422 `no history in common with main`) `DeepSeekWorktreeExecutionEngine.dispatch` **НЕ возвращает `COMPLETED`** и **НЕ записывает `https://github.com/local-repo/pulls/...`**, вызывает `resyncMirrorWithOriginMain`, помечает сессию отказом (`Belnap=FALSE`, `prUrl == null`) и возвращает `WorkerDispatchResult.failed(...)`.
   - **Заслон 4A-2 (D013):** воспроизвести конкурентный fetch зеркала при активном worktree — ветка `worker/<id>` не удаляется, коммит сохраняет родителя `main` (`merge-base` не пуст, не orphan `parents=[]`).
   - **Заслон 4B (D003/D002):** задача в Java/Maven-репозитории (`pom.xml`), вернувшая `SCOPE_INSUFFICIENT` с несуществующими `crie_*.py` (или повторно `>= 2` раз на несуществующие файлы), переводится в терминальный отказ / `NEEDS_RECOMPILATION` и не возвращается в `TaskStatus.queued`.
2. **`FileScopeEnforcerTest.java` + `LocalVerificationRunnerTest.java` + `DesignShopOrchestrationServiceTest.java`:**
   - **Заслон 4C (D006/D001):** для проекта с внешним владельцем UI (`knowledge-base-crie`):
     - попытка воркера изменить `src/main/resources/static/index.html` блокируется `FileScopeEnforcer` с физическим rollback;
     - `LocalVerificationRunner` не перезаписывает `src/main/resources/static/index.html`;
     - `DesignShopOrchestrationService.tick()` пропускает проект без создания дизайн-цикла.
3. **Фиксация и живой рантайм:**
   - Коммит `fix(d010,d003,d006): block fake local-repo PRs, terminate cross-stack SCOPE_INSUFFICIENT, enforce aesthetic-master UI boundary`.
   - Пересобрать `eneikproductionsys-backend-1`, проверить в живом рантайме: `0` ссылок `local-repo/pulls`, `0` бесконечных повторов `crie_*.py`, `0` новых дизайн-циклов по `knowledge-base-crie`, CPU `< 50%`, RAM с запасом до `1GiB`, диск `/` `< 70%`.
   - Записать доказательный отчёт в `docs/reports/PROGRAMMER_STATE.md` для финальной приёмки L1.



---

## 14. МЕХАНИЗМ №14 (P2 WORK ORDER #12 ОТ 2026-11-24 — ТАКТ 5 ПОСЛЕ ЗАКРЫТИЯ P0 #1–#3 И P1 #4): ПОДКЛЮЧЕНИЕ MEMORILLA ($K=16$) И ДИНАМИЧЕСКОЙ РОЛИ (`task.getRole()`) В СУВЕРЕННЫЕ ВОРКЕРЫ (`DeepSeek`, `LOCAL_AGY`) И ОРКЕСТРАТОР

**Статус:** P2 ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (ВЫПОЛНЯТЬ СТРОГО ПОСЛЕ ЗАКРЫТИЯ И ЖИВОЙ ВЕРИФИКАЦИИ §12 P0 #1–#3 И §13 P1 #4)  
**Основание:** Автономное поручение Оператора Дмитрия Ефремова (`2026-11-24 22:56 UTC`), спецификация Memorilla (§6 выше) и форензика L1 ([INCIDENT_DIAGNOSIS_2026-11-24_MEMORILLA_WORKERS_ROLE_WIRING.md](INCIDENT_DIAGNOSIS_2026-11-24_MEMORILLA_WORKERS_ROLE_WIRING.md)).  
**Философский корпус (верифицировано в `docs/philosopher-patterns/philosophers/`):**
- `ALONZO_CHERCH_17_RAG_GROUNDING_CAPSULE` (`D014 RAG hallucination`)
- `LYUDVIG_VITGENSHTEYN_14_ANTI_MIRROR_TELEMETRY` (`D013 Runtime drift`)
- `ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` (`D010 Data lineage loss`)
- `GILBERT_RAYL_02_INFERENTIAL_SCOREBOARD` (`D001 Semantic drift`)
- `DZHOZEF_RAZ_01_PROHIBITION_AS_CODE` (`D006 Authorization ambiguity`)
- `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`) / `ALFRED_TARSKIY_01_FALSIFICATION_HARNESS` (`D008 False green`)

**Жёсткий регламент (`GEMINI.md` §0–§1):**
- **Сначала полностью закрыть §12 (Такты 1–3) и §13 (Такт 4)** в живом рантайме.
- **Затем в Такте 5** реализовать Механизм №14 целиком с попперовскими тестами-заслонами в Docker Maven (`-m 2g`), не ослабляя защищённый контур автономии Деннетта (`DennettAutonomyFalsificationTest` — 100% green) и не внося ручных правок в репозитории продуктов.

### 14.1. Диагностированные разрывы в живом коде
1. **`GeminiContextService.java:785-1015` (`D013`/`D014`):** `buildProductWorkerLatentMemoryBlock(RoleEntity, String)` и `buildLatentSemanticMemoryBlock(String)` имеют **0 вызовов в `src/main/java`** (вызываются только в `GeminiContextServiceTest`), несмотря на включённый в живой БД флаг `gemini_context_learning_enabled=true`.
2. **`JulesDispatchService.java:698-757` (`D001`/`D013`):** при `worker_engine_mode=HYBRID` суверенный роутинг уходит в `WorkerExecutionRouter` **до** загрузки `RoleCapabilityLoader.loadRawCharter(task.getRole().getTag())` и `GeminiContextService`.
3. **`DeepSeekApiClient.java:198-242`:** получает только `roleTag` + `roleDescription` и общий статический префикс `BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX`, без реального устава роли и без ортогональных слотов Memorilla ($K=16$).
4. **`LocalAgyCliClient.java:226-276`:** в `buildAgyPrompt(...)` вообще не передаёт `task.getRole().getTag()`, `Role Description`, Role Charter и Memorilla — локальный воркер работает без ролевой идентичности.
5. **`GeminiContextService.retrieveLatentMemorySlots` (`lines 804-828`):** при `embed(query) == null` или пустом индексе молча возвращает `List.of()` без телеметрии причины.

### 14.2. Обязательные изменения L2
1. **Единый сборщик ролевого контекста и Memorilla — `SovereignWorkerContextAssembler` (`src/main/java/com/eneik/production/services/worker/SovereignWorkerContextAssembler.java`):**
   - Принимает `@Autowired(required = false) GeminiContextService` и `@Autowired(required = false) RoleCapabilityLoader` (safe-null для юнит-тестов).
   - **Динамическое принятие роли в момент диспетчеризации (`task.getRole()`, `D001` Райл):**
     - Извлекает `roleTag` и `roleDescription` из `task.getRole()`.
     - Для не-carrier задач загружает сырой устав роли через `roleCapabilityLoader.loadRawCharter(roleTag)` (кэширован по `mtime`, без лишнего I/O; ограничить бюджет устава до `<= 4000` символов, **никогда не обрезая `task.getDescription()`**).
   - **Подключение Memorilla ($K=16$) со стратификацией Тарского (`D010` Голдман + `D014` Чёрч):**
     - Формирует сфокусированный `retrievalQuery` из `mode`, `roleTag`, `roleDescription`, `task.getTitle()`, компактного среза `task.getDescription()` (`<= 600` символов) и `task.getFileScope()`.
     - **Жёсткая демаркация Тарского L0:** для `TargetContext.ORCHESTRATOR_SYSTEM` вызывает `geminiContextService.buildLatentSemanticMemoryBlock(retrievalQuery)`; для `TargetContext.PRODUCT_CODEBASE` (и любого `null`/прочего значения — fail-safe default!) вызывает строго `geminiContextService.buildProductWorkerLatentMemoryBlock(task.getRole(), retrievalQuery)` (`PRODUCT_WORKER_SOURCE_TYPES`, 0 утечек `observer_log` и `factory_mechanisms`).
     - Возвращает структурированный контекстный блок (Role Charter + Memorilla) и пишет диагностический лог с `taskId`, `roleTag`, `targetContext`, количеством инъектированных слотов Memorilla (`slots=N`) и размером блока.
2. **`DeepSeekWorktreeExecutionEngine.java` и `DeepSeekApiClient.java` (СОХРАНИТЬ CONTEXT CACHING `D006`):**
   - **Инвариант кэша DeepSeek:** константный префикс `BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX` (`DeepSeekApiClient.getOntologicalCachePrefix()`) обязан оставаться **побайтово неизменным в самом начале `systemPrompt`** (`offset 0`) для всех задач и ролей (гарантия `prompt_cache_hit_tokens`).
   - Вызывать `SovereignWorkerContextAssembler.assemble(task, mode)` **один раз** перед циклом `attempt = 1..2` в `DeepSeekWorktreeExecutionEngine.dispatch(...)` и передавать собранный блок в перегруженный `DeepSeekApiClient.generateSolution(task, fileContentsContext, account, reflectionFeedback, workerDoctrineContext)` (сохранив существующую 4-аргументную сигнатуру как делегирующую с `null`).
   - В `DeepSeekApiClient.buildUserPrompt(...)` (или в хвосте `buildSystemPrompt` строго **после** `BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX`) вставлять блок `### ACTIVE ROLE CHARTER & MEMORILLA DOCTRINE MEMORY (K=16)` без обрезки `task.getDescription()`.
3. **`LocalAgyWorktreeExecutionEngine.java` и `LocalAgyCliClient.java` (устранение слепоты к роли):**
   - Вызывать `SovereignWorkerContextAssembler.assemble(task, mode)` в `LocalAgyWorktreeExecutionEngine.dispatch(...)` один раз до цикла попыток и передавать в перегруженный `LocalAgyCliClient.generateSolution(...)` / `buildAgyPrompt(...)` (сохранив обратную совместимость существующих конструкторов и 3-аргументного `buildAgyPrompt`).
   - В `LocalAgyCliClient.buildAgyPrompt(...)` обязательно выводить `Role Tag` и `Role Description` (если `task.getRole() != null`) + блок Role Charter и Memorilla ($K=16$) от `SovereignWorkerContextAssembler`.
4. **Переключение оркестраторских/облачных потребителей с legacy top-5 на Memorilla ($K=16$):**
   - `OpsAuditorService.java:163` и `FalsificationCycleService.java:646`: перевести на `geminiContextService.buildLatentSemanticMemoryBlock(...)` (с сохранением no-throw контракта).
   - `JulesDispatchService.java:1027-1029` (облачный резерв): перевести `buildProductWorkerContextBlock` → `buildProductWorkerLatentMemoryBlock` и `buildContextBlock` → `buildLatentSemanticMemoryBlock` (строго минимальный 2-строчный точечный патч, не затрагивающий ни одной строки защищённого контура автономии Деннетта).
5. **Телеметрия деградации Memorilla в `GeminiContextService.java` (`D013` Витгенштейн):**
   - В `retrieveLatentMemorySlots(...)` добавить явное логирование (`log.debug`/`log.warn`) причины пустого результата (`learning_disabled`, `empty_corpus`, `embed_unavailable`, `below_similarity_floor`), чтобы немой провал памяти был виден в живых логах.

### 14.3. Тесты-заслоны (`KARL_POPPER_01_FALSIFICATION_HARNESS` D008, Docker Maven `-m 2g`) и живая приёмка L1
1. Создать `src/test/java/com/eneik/production/services/worker/SovereignWorkerMemorillaWiringTest.java`:
   - **Заслон 5-1 (DeepSeek Context Cache Invariance, `D006`):** `DeepSeekApiClient.buildSystemPrompt` для двух разных ролей (`BARCAN-TAG-02` и `BARCAN-TAG-06`) с разными Memorilla-блоками начинается с побайтово идентичного `DeepSeekApiClient.getOntologicalCachePrefix()`.
   - **Заслон 5-2 (Dynamic Role + Memorilla in DeepSeek, `D001`/`D014`):** при диспетчеризации задачи `BARCAN-TAG-02` промпт содержит тег роли, фрагмент Role Charter из `RoleCapabilityLoader` и секцию `MEMORILLA PRODUCT DOCTRINE MEMORY`.
   - **Заслон 5-3 (Dynamic Role + Memorilla in LOCAL_AGY, `D001`/`D013`):** `LocalAgyCliClient.buildAgyPrompt` для задачи `BARCAN-TAG-06` включает `BARCAN-TAG-06`, Role Charter и блок Memorilla (фальсифицирует прежнюю слепоту к роли).
   - **Заслон 5-4 (Tarski L0 Stratification, `ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` D010):** для задачи `TargetContext.PRODUCT_CODEBASE` (и `null`) вызывается **только** `buildProductWorkerLatentMemoryBlock(task.getRole(), query)` и **никогда** `buildLatentSemanticMemoryBlock`; `observer_log` и `factory_mechanisms` физически не могут попасть в промпт воркера. Для `TargetContext.ORCHESTRATOR_SYSTEM` вызывается `buildLatentSemanticMemoryBlock`.
   - **Заслон 5-5 (Graceful Degradation & Full Description Preservation):** при недоступности `GeminiContextService` / `RoleCapabilityLoader` (или пустых слотах) сборка промпта не бросает исключений и на 100% сохраняет `task.getDescription()`.
2. Прогнать в Docker Maven (`-m 2g`): `SovereignWorkerMemorillaWiringTest`, `GeminiContextServiceTest`, `DeepSeekApiClientTest`, `LocalAgyCliClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `LocalAgyWorktreeExecutionEngineTest` и регрессионный контрольный прогон `DennettAutonomyFalsificationTest` (100% green).
3. Пересобрать `eneikproductionsys-backend-1`, проверить в живом логе появление записей сборки ролевого контекста и Memorilla ($K=16$) при диспетчеризации суверенного воркера, коммит `feat(d014,d010,d001): wire Memorilla K=16 and dynamic BARCAN role charter into sovereign workers`, отчёт в `docs/reports/PROGRAMMER_STATE.md` для финальной приёмки L1.


---

## 15. МЕХАНИЗМ №15 (СРОЧНЫЙ WORK ORDER #13 ОТ 2026-11-25 — ТАКТ 1): ПОЛНОЕ ИСКЛЮЧЕНИЕ GOOGLE JULES ИЗ ЦЕПОЧКИ ИСПОЛНЕНИЯ (`D013` / `D006` / `D003` / `D008`)

**Статус:** СРОЧНЫЙ ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (`STANDBY СНЯТ`, ВЫПОЛНЯТЬ ПЕРВЫМ — ТАКТ 1)  
**Основание:** Срочная директива Оператора Дмитрия Ефремова (`2026-11-25 11:55:41 UTC`, [OPERATOR_DIRECTIVES.md](OPERATOR_DIRECTIVES.md#L110-L112)) и форензика L1 ([INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md](INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md)).  
**Философский корпус (верифицировано в `docs/philosopher-patterns/philosophers/`):**
- `ELVIN_GOLDMAN_06_CAUSAL_PROCESS_TRACE` (`D013 Runtime drift`): ни один триггер (роутер, fallback-ревью, планировщик, селектор аккаунтов) не должен каузально достигать Google Jules API.
- `DZHOZEF_RAZ_01_PROHIBITION_AS_CODE` (`D006 Authorization ambiguity`): деонтический запрет `eneik.jules.enabled=false` по умолчанию в коде и конфигурации без пути включения через UI/БД.
- `LYUDVIG_VITGENSHTEYN_14_ANTI_MIRROR_TELEMETRY` (`D013 Runtime drift`): верификация по живым логам контейнера.
- `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`): попперовские тесты-заслоны в Docker Maven (`-m 2g`).

### 15.1. Критические инварианты безопасности (НЕ СЛОМАТЬ СУВЕРЕННЫЙ КОНВЕЙЕР!)
1. **КРИТИЧЕСКАЯ НАХОДКА ПО `accounts` (`remotecli3..10`):** в живой БД профили `remotecli3..10` (суверенные воркеры `LOCAL_AGY`) сейчас имеют `provider = 'GOOGLE_JULES'`. Перед тем как исключить `GOOGLE_JULES` из селекторов аккаунтов, **ОБЯЗАТЕЛЬНО** перевести `remotecli3..10` на `provider = 'LOCAL_AGY'` миграцией `V147`, сохранив их `id`, `enabled=true`, `status='idle'` и историю.
2. **КРИТИЧЕСКАЯ НАХОДКА ПО `JulesDispatchService`:** класс `JulesDispatchService` (несмотря на историческое имя) обслуживает общий суверенный конвейер (`DeepSeek` + `LOCAL_AGY`): маршрутизацию через `WorkerExecutionRouter` (`lines 698-785`), `reconcileStrandedPrOpenedWorkflows` (`@Scheduled`, `line 2231`), `processPendingReviewBatch` (`@Scheduled`, `line 2472`), `detectStuck` (`@Scheduled`, `line 5262`), `reconcileTaskStatusAgainstGitHubTruth` (`@Scheduled`, `line 5664`). **НЕЛЬЗЯ** отключать бин `JulesDispatchService` или эти 4 общих расписания — нужно хирургически отсечь **только** облачные ветви Google Jules (`julesApiClient.*`, `PendingFallbackReview` на Jules, fallthrough после `WorkerExecutionRouter`).
3. **КРИТИЧЕСКАЯ НАХОДКА ПО `SessionLifecycleService`:** бин инъектируется в `BranchGarbageCollectorService:45` и `JulesDispatchService` для локальной отмены (`retireSessionOnly` / `applyLocalCancelStatus`). Оставить локальную отмену доступной, но полностью отключить удалённый Jules-планировщик (`@Scheduled cleanupEligibleSessions`) и любые HTTP DELETE к Jules API при `eneik.jules.enabled=false`.
4. **Контур Деннетта (`SLOT-14`):** `DennettAutonomyFalsificationTest` обязан оставаться **100% green**. Исторические таблицы (`jules_sessions`, `accounts`, PR-история) **НЕ удалять**.

### 15.2. Обязательные изменения L2
1. **Жёсткий флаг запрета без UI-обхода (`application.properties` + `SystemSettingsService.java` + `JulesApiClient.java`):**
   - В `src/main/resources/application.properties` явно добавить:
     `eneik.jules.enabled=${ENEIK_JULES_ENABLED:false}`
   - В `SystemSettingsService.java`: закрыть возможность включать `jules_enabled` через UI/API (`effectiveBoolean("jules_enabled")` при `eneik.jules.enabled=false` всегда возвращает `false`; попытка сохранить `jules_enabled=true` через API/UI отвергается либо деонтически игнорируется с явным предупреждением).
   - В `JulesApiClient.java`: внедрить `@Value("${eneik.jules.enabled:false}") private boolean julesFeatureEnabled;` и гарантировать short-circuit (0 исходящих HTTP-запросов к `jules.googleapis.com`) во всех методах (`createSessionDetailed`, `sendMessage`, `getSessionStatus`, `getSessionPrUrl`, `getSessionActivities`, `deleteSession`, `checkSessionRaw`, `sourceAvailability`, `isEnabled`) при `!julesFeatureEnabled`.
2. **Удаление Tier 3 `GOOGLE_JULES` из `WorkerExecutionRouter.java` (`lines 24, 75-193`) и `JulesExecutionEngine.java`:**
   - В `WorkerExecutionRouter`:
     - Удалить fallback на `julesEngine` из `resolveEngine`, `dispatch`, `dispatchLocalAgyOrJules` (переименовать в `dispatchLocalAgyOnly`), `poll`, `cancel`.
     - Маршрут в `HYBRID`: строго **DeepSeek → LOCAL_AGY** (порядок НЕ менять!).
     - Если `worker_engine_mode=JULES` — не вызывать `julesEngine`; возвращать `WorkerDispatchResult.failed("GOOGLE_JULES_DECOMMISSIONED: Google Jules is removed from the execution chain", WorkerEngineType.JULES)` (или при `resolveEngine` не возвращать `julesEngine`).
     - Если оба суверенных движка (`DeepSeek` и `LOCAL_AGY`) недоступны или вернули отказ — вернуть `WorkerDispatchResult.failed("NO_SOVEREIGN_WORKER_AVAILABLE: ...", ...)` с явной причиной, чтобы задача осталась в очереди (освободилась в `queued` через `ClaimService`), а **не** ушла в Google Jules.
   - В `JulesExecutionEngine.dispatch`: при `!julesFeatureEnabled` немедленно возвращать `WorkerDispatchResult.failed("GOOGLE_JULES_DECOMMISSIONED", WorkerEngineType.JULES)` без вызова `julesDispatchService`.
3. **Отсечение Jules API в планировщиках и обработчиках:**
   - `SessionLifecycleService.java` (`lines 105-192`): вынести/отключить `@Scheduled cleanupEligibleSessions` при `eneik.jules.enabled=false` (например, `@ConditionalOnProperty(name = "eneik.jules.enabled", havingValue = "true")` на scheduler-компоненте или ранний выход в `cleanupEligibleSessions` и `deleteRemote` без вызова `julesApiClient.deleteSession`), сохранив `retireSessionOnly` / `applyLocalCancelStatus` для локального закрытия сессий.
   - `JulesDispatchService.java`:
     - В `dispatch(...)` (`lines 698-785`): если `workerExecutionRouter` не обработал задачу или режим `JULES` — **не проваливаться** в legacy `julesApiClient.createSessionDetailed` (`lines 787-980`), а завершать сессию с `closureReason = "GOOGLE_JULES_DECOMMISSIONED"` и возвращать отказ.
     - В `dispatchInternal` (`line 396`) и `processPendingReviewBatch` (`PendingFallbackReview`, `lines 2489+`): не создавать облачные Jules-сессии при `!julesFeatureEnabled`.
     - В `pollStatus` (`lines 1188-1240`) и `ContinuousOrchestrationService.pollActiveJulesSessions()` (`lines 1036-1060`): пропускать non-sovereign legacy Jules-сессии без вызова `julesApiClient`.
   - `InternalJulesActivitiesProbeController.java`: возвращать `410 Gone` при `eneik.jules.enabled=false`.
4. **Миграция `V147` и очистка селекторов пула аккаунтов (БЕЗ удаления истории и БЕЗ поломки `remotecli3..10`!):**
   - Создать `src/main/resources/db/migration/V147__decommission_jules_cloud_accounts_and_retag_local_agy.sql`:
     - Перетегировать суверенные локальные профили: `UPDATE accounts SET provider = 'LOCAL_AGY' WHERE LOWER(name) LIKE 'remotecli%' AND UPPER(COALESCE(provider, 'GOOGLE_JULES')) = 'GOOGLE_JULES';`
     - Декомиссировать все оставшиеся облачные Jules-аккаунты (включая stray `eneikcoworking-ctrl` со `status='idle', enabled=false`): `UPDATE accounts SET status = 'decommissioned', enabled = FALSE WHERE UPPER(COALESCE(provider, 'GOOGLE_JULES')) = 'GOOGLE_JULES';`
     - **НИ ОДНОЙ строки из `accounts` или `jules_sessions` НЕ удалять!**
   - `AccountRepository.java`: во всех селекторах выбора/подсчёта рабочих аккаунтов (`lockNextJulesAccountWithCapacity`, `lockNextIdleAccountForProject`, `lockNextIdleAccountForProjectAndCapability`, `existsJulesAccountWithCapacity`, `findAvailableForProjectOrderByNameAsc`, `countOperationalAccounts`, `countLiveAccounts`) исключить `UPPER(COALESCE(provider, 'GOOGLE_JULES')) = 'GOOGLE_JULES'`.
   - `AccountHealthService.java`: игнорировать `GOOGLE_JULES` в `recoverEligibleAccounts`, `resetDailyLimitedAccounts`, `reclassifyPreconditionDailyLimitedAccounts` и `logStaleDisabledAccounts` (прекратить 15-минутный спам про `eneikcoworking-ctrl`, сохранив восстановление `DEEPSEEK` и `LOCAL_AGY`).

### 15.3. Тесты-заслоны (`KARL_POPPER_01_FALSIFICATION_HARNESS`, Docker Maven `-m 2g`) и живая приёмка
1. Создать `src/test/java/com/eneik/production/services/worker/JulesDecommissioningFalsificationTest.java` (и обновить `DennettCranesHomeostasisTest.java` на суверенный failover `DeepSeek → LOCAL_AGY`):
   - **Заслон 13-1 (Router Never Picks Jules):** при любом режиме (`HYBRID`, `JULES`, `LOCAL_AGY`, `DEEPSEEK_WORKTREE`) и при недоступности/падении обоих суверенных движков `WorkerExecutionRouter` **никогда** не вызывает `JulesExecutionEngine`, возвращает `WorkerDispatchResult.failed(...)` с явной причиной, а при доступности DeepSeek / LOCAL_AGY сохраняет точный порядок `DeepSeek → LOCAL_AGY`.
   - **Заслон 13-2 (Zero Jules API Calls & No UI Re-enable):** `JulesApiClient` при `eneik.jules.enabled=false` (даже если в `system_settings` записано `jules_enabled=true`) не совершает ни одного HTTP-вызова; `SessionLifecycleService.cleanupEligibleSessions()` и `JulesDispatchService` не вызывают `julesApiClient`.
   - **Заслон 13-3 (Account Pool & `V147` Integrity):** интеграционный тест на H2 + Flyway (`V1..V147`) подтверждает, что `remotecli3..10` получили `provider='LOCAL_AGY'` и выбираются, а `GOOGLE_JULES`-аккаунты не выбираются ни одним селектором `AccountRepository`, при этом исторические записи `accounts` и `jules_sessions` сохранены.
2. Прогнать в Docker Maven (`-m 2g`): `JulesDecommissioningFalsificationTest`, `DennettCranesHomeostasisTest`, `DennettAutonomyFalsificationTest` (100% green), `FlywayMigrationValidationTest`, `SessionLifecycleServiceTest`, `SessionLifecycleServiceFalsificationTest`, `AccountHealthServiceTest`, `JulesDispatchServiceTest`.
3. Пересобрать `eneikproductionsys-backend-1` (`docker compose up -d --build backend`), подтвердить в живом логе за 15+ мин: `0` обращений к Jules API, `0` запусков `SessionLifecycleService` remote cleanup, `0` предупреждений `AccountHealthService` про `eneikcoworking-ctrl`, `remotecli3..10` и `deepseek-worker-1..8` доступны.
4. Коммит `fix(d013,d006): decommission Google Jules from execution chain and retag remotecli pool to LOCAL_AGY`, отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.

---

## 16. МЕХАНИЗМ №16 (СРОЧНЫЙ WORK ORDER #14 ОТ 2026-11-25 — ТАКТ 2 ПОСЛЕ ПРИЁМКИ/ЗАКРЫТИЯ WO #13): НАКОПЛЕНИЕ И КОНСОЛИДАЦИЯ ВИШЛИСТОВ ЗАМОРОЖЕННЫХ ПРОЕКТОВ (`D010` / `D012` / `D002` / `D008`)

**Статус:** СРОЧНЫЙ ОБЯЗЫВАЮЩИЙ НАРЯД L1 → L2 (ВЫПОЛНЯТЬ ВТОРЫМ — ТАКТ 2, СТРОГО ПОСЛЕ ЗАКРЫТИЯ §15)  
**Основание:** Срочная директива Оператора Дмитрия Ефремова (`2026-11-25 11:55:41 UTC`, [OPERATOR_DIRECTIVES.md](OPERATOR_DIRECTIVES.md#L110-L112)) и форензика L1 ([INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md](INCIDENT_DIAGNOSIS_2026-11-25_WO13_WO14_JULES_REMOVAL_FROZEN_WISHLISTS.md)).  
**Философский корпус (верифицировано в `docs/philosopher-patterns/philosophers/`):**
- `ELVIN_GOLDMAN_01_RELIABILITY_CHAIN` (`D010 Data lineage loss`): источник, роль, временная метка и неразрывная ссылка `merged_into_wishlist_id` / `consolidated_from_ids` у каждой записи.
- `NUEL_BELNAP_03_TRUTH_STATUS_TABLE` (`D012 Policy contradiction` / `D002 Invalid state`): явные статусы `deferred_frozen` и `consolidated`; противоречащие директивы (`BOTH`) никогда не затираются молча.
- `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`): попперовские тесты-заслоны на накопление, группировку, lineage, идемпотентность и сохранение конфликтов.

### 16.1. Обязательные изменения L2
1. **Схема БД и модель (`V148__wishlist_frozen_consolidation_lineage.sql` + `WishlistStatus.java` + `WishlistEntity.java` + `WishlistResponseDto.java`):**
   - В `WishlistStatus.java`: добавить `deferred_frozen` (15 симв.) и `consolidated` (12 симв.) — оба укладываются в `VARCHAR(24)` (`V14`).
   - В `V148__wishlist_frozen_consolidation_lineage.sql`:
     - `ALTER TABLE wishlist ADD COLUMN merged_into_wishlist_id UUID NULL REFERENCES wishlist(id) ON DELETE SET NULL;`
     - `ALTER TABLE wishlist ADD COLUMN consolidated_from_ids TEXT NULL;`
     - `ALTER TABLE wishlist ADD COLUMN consolidation_conflict BOOLEAN NOT NULL DEFAULT FALSE;`
     - `ALTER TABLE wishlist ADD COLUMN consolidation_notes TEXT NULL;`
     - `CREATE INDEX idx_wishlist_project_merged_into ON wishlist(project_id, merged_into_wishlist_id);`
   - В `WishlistEntity.java`: добавить поля + геттеры/сеттеры; убедиться, что `movable()` возвращает `false` для `deferred_frozen` и `consolidated`.
   - В `WishlistResponseDto.java` (с сохранением обратной совместимости конструктора): пробросить `mergedIntoWishlistId`, `consolidatedFromIds`, `consolidationConflict` (при необходимости).
2. **Приём вишлистов в замороженный проект без отклонения и без декомпозиции (`OperationalPolicyService.java` + `ProjectFlowService.java`):**
   - `ProjectStatus.frozen.isOperational()` (`ProjectStatus.java:40`) **НЕ МЕНЯТЬ** (должен оставаться `false`, `DennettAutonomyFalsificationTest` обязан остаться green!).
   - `OperationalPolicyService.java:116`: разрешить `OperationalAction.ADD_WISHLIST` также для `ProjectStatus.frozen` (и `waiting`), оставив запрет для `accepted`, `archived`, `analyzing` и сохранив полный запрет `ORCHESTRATE`, `DISPATCH_*`, `MERGE_PR`, `RECOVER_*` для `frozen`.
   - `ProjectFlowService.addWishlistItem` (`lines 804-832`): если `project.getStatus() == ProjectStatus.frozen` (или `ProjectStatus.waiting`), сохранять запись в статусе **`WishlistStatus.deferred_frozen`** (сохраняя `content`, `source`, `sourceRoleTag`, `createdAt`, `targetContext`), **НЕ** запуская декомпозицию и **НЕ** создавая задач.
3. **Сервис консолидации при разморозке (`FrozenWishlistConsolidationService.java`):**
   - Новый выделенный сервис (подключается в `ProjectFlowService.activateProject` при переходе с `frozen` → `active`, а также вызывается как идемпотентный защитный этап в `ProjectFlowService.executeOrchestrate` строго **до** любой декомпозиции).
   - Алгоритм `consolidateForProject(UUID projectId)` (в короткой транзакции БД, без сетевого I/O, `HikariPool`-safe):
     1. Загружает все записи проекта в статусе `WishlistStatus.deferred_frozen`, а также нескомпилированные корневые `pending`-записи, у которых `originWishlistId == null`, `mergedIntoWishlistId == null`, `consolidatedFromIds == null` (это автоматически подхватит 3 существующие записи в `knowledge-base-crie` `caa495f4`, `e41fc341`, `62f73c58` при разморозке, без ручного вмешательства!).
     2. Если кандидатов `0` — немедленный no-op (строгая идемпотентность).
     3. Группирует кандидатов по смыслу (связные компоненты по нормализованному сходству токенов/якорей + совместимость `targetContext`, с соблюдением запрета слияния записей с разными непустыми `sourceTaskId` и разных скомпилированных слайсов).
     4. **Детекция противоречий (`NUEL_BELNAP_03_TRUTH_STATUS_TABLE`, D012):** внутри каждой группы проверяет пары на полярные/конфликтующие директивы (например, пары «добавить/включить/разрешить/оставить/использовать» vs «удалить/убрать/отключить/запретить/не использовать» в отношении общего объекта, или взаимоисключающие целевые значения). При обнаружении противоречия:
        - записи **НЕ** сливаются молча;
        - в обобщённой записи выставляется `consolidationConflict = true`, в `consolidationNotes` и в тексте `content` добавляется явный раздел `[CONFLICT DETECTED — REQUIRES RESOLUTION]` с цитированием обеих сторон, их `id`, источников/ролей и временных меток `createdAt`.
     5. Для каждой группы формирует **одну** обобщённую запись (`WishlistStatus.pending`):
        - `content`: структурированное обобщение группы + явный блок `Lineage / Source Wishlists` с перечнем всех исходных `id`, `source`, `sourceRoleTag` и `createdAt`;
        - `consolidatedFromIds`: сериализованный JSON-массив исходных UUID (в детерминированном хронологическом порядке);
        - `source` и `sourceRoleTag`: канонические (если среди исходников есть `client` → `source = client`, `sourceRoleTag = null`; если только `role` → объединённый валидный `BARCAN-TAG-XX` через `WishlistEntity.validateCanonicalSourceRoleTag`).
     6. Каждую исходную запись группы переводит в `WishlistStatus.consolidated` с `mergedIntoWishlistId = consolidated.getId()` (**не удаляет** и не переписывает её исходный `content`/`createdAt`!).
     7. В декомпозицию (`executeOrchestrate`) идут строго обобщённые `pending`-записи.
4. **Согласованность знаменателей (`ClientDeliverableReadinessService` + `FlowSpineService` + `OperationalTruthService`):**
   - Исключить `WishlistStatus.consolidated` из незакрытых знаменателей (аналогично `dismissed`), а `deferred_frozen` не считать активным `pendingWishlist` для запуска декомпозиции.

### 16.2. Тесты-заслоны (`KARL_POPPER_01_FALSIFICATION_HARNESS`, Docker Maven `-m 2g`) и живая приёмка
1. Создать `src/test/java/com/eneik/production/services/FrozenWishlistConsolidationTest.java`:
   - **Заслон 14-1 (Frozen Accumulation, No Tasks):** `addWishlistItem` для `ProjectStatus.frozen` сохраняет запись в `WishlistStatus.deferred_frozen` (сохранены текст, источник/роль, `createdAt`), не отклоняется `OperationalPolicyService` и создаёт `0` задач; при этом `ORCHESTRATE` / `DISPATCH_QUEUED_TASKS` для `frozen` по-прежнему запрещены.
   - **Заслон 14-2 (Semantic Grouping + Lineage):** при разморозке (`activateProject`) $N$ близких накопленных записей сворачиваются в `1` обобщённую `pending`-запись с `consolidatedFromIds` на все $N$ UUID, а все $N$ исходных записей сохраняются в БД со статусом `consolidated` и `mergedIntoWishlistId = <id обобщённой>`.
   - **Заслон 14-3 (Idempotency):** повторная заморозка/разморозка и повторный вызов `consolidateForProject` не создают дубликатов обобщённых записей (`count == 1`).
   - **Заслон 14-4 (Conflict Preservation, Belnap BOTH):** противоречащие накопленные записи (например, «включить X» и «полностью отключить и удалить X») не сливаются молча — `consolidationConflict == true`, обе позиции и оба исходных `id` явно присутствуют в обобщённой записи.
   - **Заслон 14-5 (H2 + Flyway `V1..V148`):** миграция `V148` проходит `FlywayMigrationValidationTest`, а существующие `pending`-записи на замороженном проекте подхватываются консолидацией при разморозке.
2. Прогнать в Docker Maven (`-m 2g`): `FrozenWishlistConsolidationTest`, `FlywayMigrationValidationTest`, `DennettAutonomyFalsificationTest` (100% green), `ProjectFlowIntegrationTest` / `ProjectFlowServiceTest`, `ClientDeliverableReadinessServiceTest`.
3. Пересобрать `eneikproductionsys-backend-1`, проверить на живом рантайме `UP`, `0` ошибок старта/Flyway, 3 существующих вишлиста `knowledge-base-crie` не тронуты вручную.
4. Коммит `feat(d010,d012): accumulate wishlists for frozen projects and consolidate with lineage on unfreeze`, отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.


---

## 17. Work Order #15 (Механизм №17, `D003`/`D002`/`D008`): Устранение `H2 22001` на `projects.github_repository_status`, защита от double-fault при провижининге и завершение онбординга `eneik-factory-v2`

**Основание (живой факт из рантайма `2026-11-29` + директива Оператора «Да запускай всё аккуратно»):**
- При создании продукта `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) `POST /api/projects` создал репозиторий `https://github.com/eneikdru/eneik-factory-v2` (GitHub ID `1476742914`) и запись в `projects`, но финальный `projectRepository.save(saved)` в `ProjectFlowService.createProject` (`lines 394-404`) упал с `H2 22001: Value too long for column "GITHUB_REPOSITORY_STATUS CHARACTER VARYING(512)"` (строка предупреждения о webhook длиной `901` символ).
- Кроме того, в `catch (Exception e)` (`lines 405-411`) `saved` сохранял грязное поле `githubRepositoryStatus` длиной `901` и повторно падал на `projectRepository.save(saved)` (**double-fault**, `D002 Invalid state`), оставив `repository_url = NULL`, `repo_url = NULL`, `github_repository_id = NULL`, `factory_status = NULL`.

**Философский базис (RAG-корпус):**
- `SABINA_LEONELLI` (`D003 Contract drift`): контракт схемы БД обязан соответствовать реальному диапазону внешних провижининг-статусов, а граница персистентности обязана валидировать/нормализовать длину без потери диагностики.
- `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`): воспроизводимый тест-заслон на реальной H2 + Flyway `V1..V149` с 901+ символьным `githubRepositoryStatus` и проверкой защиты от double-fault в `catch`.

### 17.1. Обязательные изменения L2 (строго 1 механизм за такт)
1. **Миграция Flyway `V149__widen_project_provisioning_status_columns.sql`:**
   - Расширить `projects.github_repository_status` (и `linear_project_status`, если оно также `VARCHAR(512)`) до `VARCHAR(4096)` (или `TEXT`, совместимого с H2 и PostgreSQL).
   - Идемпотентно завершить онбординг застрявшей записи `eneik-factory-v2` (`id = 'a5e92846-907c-4f8a-ae55-f7f85403e7ab'`), **только если** `repository_url IS NULL`: заполнить `repository_url = 'https://github.com/eneikdru/eneik-factory-v2'`, `repo_url = 'https://github.com/eneikdru/eneik-factory-v2'`, `github_repository_id = '1476742914'`, `github_repository_status = 'created_with_webhook_warning'`, `factory_status = 'ready_with_warnings'` (не трогая `status = 'active'` и остальные проекты).
2. **Контракт модели и защита от переполнения (`ProjectEntity.java`, `ProjectFactoryService.java`, `ProjectFlowService.java`):**
   - **Разрешение L1 на хирургическую правку в защищённых файлах:** допускается только обновление `@Column(name = "github_repository_status", length = 4096)` (и безопасное усечение/нормализация статуса до лимита колонки, например `MAX_PROVISION_STATUS_LEN = 4000`, в `ProjectFactoryService` / `ProjectEntity`) и защита от double-fault в `ProjectFlowService.createProject` (`catch`: очищать/безопасно усекать длинные статусные поля перед `save(saved)`). Логику автономии Деннетта и `ProjectStatus` **не трогать** (`DennettAutonomyFalsificationTest` обязан остаться `100% green`).
3. **Тесты-заслоны (`KARL_POPPER_01_FALSIFICATION_HARNESS`, Docker Maven `-m 2g`):**
   - Добавить тест-заслон (например, `ProjectProvisioningStatusContractTest.java`):
     - **Заслон 15-1 (`D003`):** `createProject` / сохранение `ProjectEntity` с `githubRepositoryStatus` длиной `> 901` символов (и `> 4096` символов) на реальной H2 + Flyway `V1..V149` проходит без `SQL 22001`, сохраняет `repositoryUrl`, `repoUrl`, `factoryStatus` и диагностику статуса.
     - **Заслон 15-2 (`D002` Double-Fault Guard):** при исключении в `projectFactoryService.provision` или ошибке сохранения `catch`-блок `createProject` не падает повторно и фиксирует валидный `factoryStatus = "provision_failed"`.
     - **Заслон 15-3 (`FlywayMigrationValidationTest` + `DennettAutonomyFalsificationTest`):** `100% green` без ослабления проверок.
4. **Живая верификация (`docker compose up -d --build backend`):**
   - Проверить `V149` в логе старта бэкенда (`0` ошибок Flyway/Hikari), `:8080/actuator/health` → `UP`.
   - Проверить через `GET /api/projects`, что у `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) заполнены `repositoryUrl`, `repoUrl`, `githubRepositoryId = "1476742914"`, `factoryStatus != null`, `status = "active"`.
   - Ручных правок репозитория `eneik-factory-v2` и других продуктов **не производить**.
5. **Фиксация:** коммит `fix(d003,d002): widen github_repository_status (V149), guard double-fault and finish eneik-factory-v2 onboarding` + отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.

---

## 18. Work Order #16 (Механизм №18, `D013`/`D006`/`D003`/`D008`): Автономный детерминированный фидер и сторож очереди `EWO-01..EWO-05` (`scripts/ewo_autopilot_feeder.py`)

**Основание (директива Оператора «Полный автопилот», `2026-11-29 16:17 UTC` + живая диагностика L1 `16:43 UTC`):**
- Оператор утвердил пакет `EWO-01..EWO-05` (`/opt/EneikProductionSys-v2/docs/factory-2.0/EVOLUTION_WORK_ORDERS.md`) целиком и перевёл систему в режим **Management by Exception** (Класс A/B — без подтверждений, Класс C — стоп-кран Бучак).
- Чтобы система не останавливалась между `EWO-01..EWO-05` и не тратила LLM-токены на поллинг, нужен лёгкий детерминированный Python-фидер без модификации `LOCKED_AUTONOMY` файлов (включая `scripts/autonomous_factory_relay.py`).
- **Живой замер контракта API (`D003` Леонелли, `16:42 UTC`):** вызов `GET /internal/tasks/status-counts` с хоста через Docker-мост (`172.18.0.1`) отклоняется `ApiAuthorizationInterceptor` с `HTTP 403 FORBIDDEN`. Канонический публичный источник истины для хостового фидера — `GET /api/projects/{id}/flow-core` (`HTTP 200`, объект `snapshot.counts` + `snapshot.currentState` + `snapshot.blockingReason`) и `GET /api/wishlist?projectId={id}` (`HTTP 200`).

**Карта ответственных механизмов и контракта:**
- `scripts/ewo_autopilot_feeder.py` — детерминированный фидер и сторож (Python 3 stdlib, 0 правок в `LOCKED_AUTONOMY` и продуктах).
- `/opt/EneikProductionSys-v2/scripts/entity_leak_guard.py` — слепой SHA-256 заслон Zero-Leak (Класс C).
- `FlowSpineService` (`GET /api/projects/{id}/flow-core`) — единый контракт состояния и счётчиков задач (`queuedTasks`, `activeTasks`, `reviewTasks`, `blockedTasks`, `failedTasksTotal`, `doneTasks`, `mainCiGreen`, `decompositionComplete`).
- `ProjectFlowService` (`GET /api/wishlist?projectId=...`, `POST /api/wishlist`) — идемпотентная подача вишлистов (`source="client"`, `sourceRoleTag=null`).
- `docs/reports/AUTOPILOT_DIGEST.md` — компактный операционный дайджест (`<= 25` строк).

**Философский базис (RAG-корпус):**
- `LARA_BUCHAK` (REU / Tail-Risk Veto, `D006`): безусловная пауза при `entity_leak_guard > 0`, диске `/` `>= 78%`, недоступности `:8080` или `>= 3` подряд провалах.
- `SABINA_LEONELLI` (`D003 Contract drift`): строгое использование подтверждённого контракта `/api/projects/{id}/flow-core` + `/api/wishlist` (запрет зависимости от хостового `/internal/*`).
- `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008`): воспроизводимые unit-тесты на каждый стоп-кран и переход очереди.
- `ANGELA_POTOCHNIK` (`D010`): один компактный скрипт без лишних абстракций (subtraction-first).

### 18.1. Обязательные изменения L2 (строго 1 механизм за такт)
1. **Создать `scripts/ewo_autopilot_feeder.py`** (только стандартная библиотека Python 3, **0 правок в `LOCKED_AUTONOMY` и репозиториях продуктов**):
   - Парсит `EWO-01..EWO-05` из `/opt/EneikProductionSys-v2/docs/factory-2.0/EVOLUTION_WORK_ORDERS.md`.
   - Хранит идемпотентное состояние в JSON-файле (по умолчанию `/tmp/eneik_ewo_autopilot.state.json` или путь из `--state-file`), поддерживает флаг `--dry-run`.
   - **Стоп-краны Класса C (проверяются до любых действий):**
     1. Запуск `python3 /opt/EneikProductionSys-v2/scripts/entity_leak_guard.py --path /opt/EneikProductionSys-v2/docs/factory-2.0/` (ненулевой код возврата -> `STOP_LEAK_DETECTED`).
     2. Диск `/` `>= 78.0%` (`os.statvfs("/")`) -> `STOP_DISK_CRITICAL`.
     3. `:8080/actuator/health` не возвращает `springBootStatus == "UP"` -> `STOP_BACKEND_DOWN`.
   - **Проверка очереди `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
     - Читает существующие вишлисты `GET /api/wishlist?projectId=...` (идемпотентность: если `[EWO-0N]` уже присутствует в любом статусе, повторно не отправлять).
     - Читает `GET /api/projects/{id}/flow-core` (`snapshot.currentState`, `snapshot.blockingReason`, `snapshot.counts`) — **НЕ вызывать** `/internal/tasks/status-counts` (даёт `403` с хоста).
     - Условие подачи следующего `EWO-(N+1)` в `POST /api/wishlist` (`source="client"`, `sourceRoleTag=null`): нет вишлистов в статусах `pending`/`compiling`; в `snapshot.counts` `queuedTasks == 0`, `activeTasks == 0`, `reviewTasks == 0`, `blockedTasks == 0`, `failedTasksTotal == 0`, `mainCiGreen == True`; `snapshot.currentState` не входит в `{"SYSTEM_STALLED", "BLOCKED_BY_FAILED_FRONTIER", "DECOMPOSING"}`.
     - При обнаружении `SYSTEM_STALLED` или `BLOCKED_BY_FAILED_FRONTIER` — фиксирует инцидент и инкрементирует счётчик провалов; на 3-м подряд провале ставит ветку на паузу (`STOP_STALL_LIMIT`). При нормальном состоянии счётчик провалов сбрасывается в `0`.
   - Обновляет компактный дайджест `docs/reports/AUTOPILOT_DIGEST.md` (`<= 25` строк: текущий EWO, `currentState`, `snapshot.counts`, ресурсы хоста, стоп-краны).
2. **Тесты-заслоны (`scripts/test_ewo_autopilot_feeder.py`, запуск `python3 -m unittest`):**
   - Заслон 16-1: стоп-кран при утечке (`entity_leak_guard` rc != 0) блокирует подачу следующего EWO.
   - Заслон 16-2: стоп-кран при диске `>= 78%` блокирует подачу.
   - Заслон 16-3: идемпотентность — уже поданный `[EWO-01]` не дублируется.
   - Заслон 16-4: чистый переход `EWO-01 -> EWO-02` при пустой активной очереди (`pending/compiling == 0`, `queued/active/review/blocked/failed == 0`, `mainCiGreen == True`).
   - Заслон 16-5: пауза при `3` подряд `SYSTEM_STALLED` (`STOP_STALL_LIMIT`).
3. **Живая проверка:** выполнить `python3 scripts/ewo_autopilot_feeder.py --dry-run` на реальном `:8080`, убедиться в `HTTP 200` без `403`, в распознавании поданного `[EWO-01]` (`7c7ada6f-d12f-4f30-a2f4-db3d09755f5d`) без дубликата и в генерации `docs/reports/AUTOPILOT_DIGEST.md`.
4. **Фиксация:** коммит `feat(autopilot): add deterministic EWO-01..05 autopilot feeder with Buchak stop-gates` + отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.



---

## §19. Work Order #17 (Механизм №19, P0 — Срочный сбой автономии создания/синхронизации репо: `D013` Runtime Drift + `D002` Invalid State + `D008` Popper)
- **Приоритет:** **P0 (ВЫСШИЙ, впереди всех остальных задач; `STANDBY СНЯТ`)**.
- **Полная форензика L1 и контракт механизмов:** [INCIDENT_DIAGNOSIS_2026-11-29_WO17_BARE_MIRROR_SELF_HEAL.md](INCIDENT_DIAGNOSIS_2026-11-29_WO17_BARE_MIRROR_SELF_HEAL.md).
- **Живой факт сбоя (подтверждено `2026-11-29 17:15 UTC`):**
  - Единственный активный продукт `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`, `status=active`, `repo=https://github.com/eneikdru/eneik-factory-v2`) застрял в цикле `SYSTEM_STALLED` / `DECOMPOSING` (`queuedTasks = 1`, `activeTasks = 0`, задача `7c112bb4-1beb-4799-bb89-29731834b310` в `identical-unattributed-refusal backoff cooldown`).
  - На GitHub репозиторий `https://github.com/eneikdru/eneik-factory-v2` существует и содержит ветку `main` (`pom.xml` присутствует, `mainCiGreen = true`).
  - Внутри контейнера `eneikproductionsys-backend-1` в `/var/lib/eneik/mirrors/eneik-factory-v2.git/config` **отсутствует `url = ...` в секции `[remote "origin"]`**, а `git show-ref` возвращает пустоту (`0` веток).
  - Коренная причина в `src/main/java/com/eneik/production/services/worker/worktree/GitWorktreeExecutionManager.java` — метод **`getOrCreateBareMirror(ProjectEntity project)`** (строки `92–121`, вызываемый из `resolveBaseRepository(ProjectEntity)` на строке `84`): если папка bare-зеркала уже существует (создана через `git init --bare` до появления `repoUrl`), ветка `else` (`lines 106–116`) не проверяет/не устанавливает `remote.origin.url`, **игнорирует возвращаемый `int` exit code от `git fetch origin`** (128) и возвращает пустое зеркало, на котором `createWorktree` падает с `git worktree add exited with code 128`.
- **Задача L2 (ровно один механизм за такт, 0 правок в `LOCKED_AUTONOMY`, 0 ручных правок продукта и `/var/lib/eneik/mirrors/*`):**
  1. **Самовосстановление зеркала в `GitWorktreeExecutionManager.java`:**
     - Выделить единый helper `resolveEffectiveRepoUrl(ProjectEntity project)` (сначала `project.getRepoUrl()`, фолбэк `project.getRepositoryUrl()`) и `resolveAuthenticatedCloneUrl(String repoUrl)` (единообразное применение GitHub token для `github.com`).
     - Добавить helper `ensureOriginRemoteUrl(Path repoPath, ProjectEntity project)`: если `effectiveRepoUrl` не пуст, проверить `git config --get remote.origin.url` и, если URL отсутствует/пуст или не совпадает с целевым `authenticatedUrl` (с нормализацией), записать `git config remote.origin.url <authenticatedUrl>`.
     - В `getOrCreateBareMirror(ProjectEntity project)` (ветка `else`, когда `mirrorPath` уже существует) под `mirrorLocks`:
       - вызвать `ensureOriginRemoteUrl(mirrorPath, project)` и `ensureSafeOriginFetchRefspec(mirrorPath)`;
       - сохранить и проверить `int fetchExit = runCommand(mirrorPath, 60, "git", "fetch", "origin", SAFE_ORIGIN_FETCH_REFSPEC, "--prune")`;
       - проверить наличие `refs/remotes/origin/<defaultBranch>` (или `refs/heads/<defaultBranch>`, где `defaultBranch` из `project.getDefaultBranch()` с фолбэком `"main"`);
       - если `fetchExit != 0` или целевая ветка отсутствует при непустом `effectiveRepoUrl` и `isBareMirrorDirectory(mirrorPath)` — автоматически переинициализировать зеркало (`deleteRecursively(mirrorPath.toFile())` + `initializeBareMirror(mirrorsDir, mirrorPath, project)`), не возвращая пустое/битое зеркало в `createWorktree`.
     - В `resyncMirrorWithOriginMain(ProjectEntity project)` (строки `140–156`) и `initializeBareMirror(...)` (строка `186`) также использовать `resolveEffectiveRepoUrl` и `ensureOriginRemoteUrl` до `git fetch --force`.
  2. **Попперовский тест-заслон (`D008`) в `src/test/java/com/eneik/production/services/worker/worktree/GitWorktreeExecutionManagerTest.java`:**
     - Воспроизвести реальный сбой: создать существующий пустой bare-mirror (`git init --bare` + `remote.origin.fetch` без `remote.origin.url`, как в `/var/lib/eneik/mirrors/eneik-factory-v2.git/config`), передать `ProjectEntity` с валидным локальным bare-remote `repoUrl` (с веткой `main` и коммитом), вызвать `resolveBaseRepository` / `getOrCreateBareMirror` + `createWorktree` и доказать, что зеркало само восстановило `remote.origin.url`, подтянуло `refs/remotes/origin/main` и успешно создало worktree.
     - Добавить кейс с `repoUrl == null` и заполненным `repositoryUrl` (фолбэк контракта `D003`).
  3. **Прогон тестов в Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `mvn test -Dtest=GitWorktreeExecutionManagerTest,BareMirrorPoolLifecycleTest,DennettAutonomyFalsificationTest` — **100% green**.
  4. **Пересборка бэкенда и живая верификация:**
     - Пересобрать и перезапустить `eneikproductionsys-backend-1` (`docker compose up -d --build backend`).
     - Проверить в живом рантайме (строго без ручных правок зеркала!), что `GitWorktreeExecutionManager` сам восстановил `/var/lib/eneik/mirrors/eneik-factory-v2.git`, `git show-ref` показывает `refs/remotes/origin/main`, и `eneik-factory-v2` вышел из `SYSTEM_STALLED` / cooldown (задача ушла в исполнение воркеру).
  5. **Фиксация:** семантический коммит `fix(d013,d002): self-heal empty bare mirror missing origin url in GitWorktreeExecutionManager` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.

---

## §20. Work Order #18 (Механизм №20, P0 — Логика ядра: каузальная дифференциация dispatch backoff после починки станка, `D007` Поточник/Перл + `D013` Runtime Drift + `D008` Popper)
- **Приоритет:** **P0 (ВЫСШИЙ, выдан суверенным решением L1 на основании директивы Оператора `17:32`/`17:39 UTC` — лечим Логику без синекуры)**.
- **Эмпирический факт сбоя (подтверждено `2026-11-29 17:39 UTC`):**
  - WO #17 (`235fb331`) уже починил самовосстановление bare-зеркала и задеплоен в `eneikproductionsys-backend-1` (`UP`).
  - Несмотря на починку и перезапуск станка, задача `7c112bb4-1beb-4799-bb89-29731834b310` по `eneik-factory-v2` всё равно простаивает ~40 минут в `exponential dispatch backoff cooldown` до `18:06:57Z`.
  - Коренная причина в `src/main/java/com/eneik/production/services/ClaimService.java` (`getTaskBackoffUntil` / `readTaskBackoffFromPayload` / `isIdenticalUnattributedRefusalThrottled`, строки `897–955`, `1269+`): `PAYLOAD_DISPATCH_BACKOFF_UNTIL` не различает **инфраструктурный отказ станка** (битое зеркало / `git worktree` / `exit 128`, который устраняется перезапуском/фиксом бэкенда), **квотный лимит** (`HTTP 429` / `quota reached`, который при рестарте сбрасывать нельзя) и **содержательный отказ воркера**.
- **Задача L2 (ровно один механизм за такт; 0 правок в `LOCKED_AUTONOMY`, БД и репозиториях продуктов):**
  1. **Каузальная классификация и `runtimeBootInstant` в `ClaimService.java`:**
     - Зафиксировать `Instant runtimeBootInstant` (по умолчанию `Instant.now()` при создании бина; предусмотреть package-private метод/конструктор для детерминированного тестирования).
     - Ввести enum `DispatchFailureCategory { INFRASTRUCTURE_MIRROR_WORKTREE, QUOTA_RATE_LIMIT, WORKER_EXECUTION_FAILURE }` и метод `classifyDispatchFailureCategory(String reason)`:
       - `QUOTA_RATE_LIMIT`: совпадение с `isQuotaOrRateLimitReason(reason)`.
       - `INFRASTRUCTURE_MIRROR_WORKTREE`: маркеры инфраструктурного сбоя станка (`git worktree`, `bare mirror`, `remote.origin`, `exited with code 128`, `does not appear to be a git repository`, `failed to create worktree`, `mirror`, `worktree`).
       - `WORKER_EXECUTION_FAILURE`: прочие отказы.
     - При записи `PAYLOAD_DISPATCH_BACKOFF_UNTIL` в `task.payload` дополнительно сохранять `dispatch_backoff_category` и `dispatch_backoff_set_at` (ISO-8601).
     - В `readTaskBackoffFromPayload(TaskEntity task)`: если backoff был выставлен **до** `runtimeBootInstant` (`setAt.isBefore(runtimeBootInstant)`, либо `setAt` отсутствует в legacy payload до WO #18) **И** категория является `INFRASTRUCTURE_MIRROR_WORKTREE` (или для legacy payload без категории — в `task.getJulesDispatchStatus()` присутствует инфраструктурный маркер `classifyDispatchFailureCategory(...) == INFRASTRUCTURE_MIRROR_WORKTREE`), возвращать `null` (устаревший инфраструктурный cooldown аннулируется после перезапуска/починки станка).
     - **Критическая защита от регрессии WO #10 (`130% CPU` и шторм 429):** для `QUOTA_RATE_LIMIT` (независимо от рестарта) и для любых отказов, случившихся **после** `runtimeBootInstant`, экспоненциальный backoff сохраняется на 100%.
     - В `isIdenticalUnattributedRefusalThrottled(UUID taskId, Instant now)`: не блокировать задачу по инфраструктурным отказам (`INFRASTRUCTURE_MIRROR_WORKTREE`), произошедшим до `runtimeBootInstant`.
  2. **Попперовские тесты-заслоны (`D008`) в `src/test/java/com/eneik/production/services/ClaimServiceTest.java`:**
     - `Gate 18-1`: задача с `INFRASTRUCTURE_MIRROR_WORKTREE` (и legacy payload без `dispatch_backoff_category`, но с `git worktree` в `julesDispatchStatus`), записанным до `runtimeBootInstant`, разблокируется сразу после рестарта (`isTaskInDispatchBackoff == false`).
     - `Gate 18-2`: та же инфраструктурная ошибка, возникшая **после** `runtimeBootInstant`, **остаётся в backoff** (`isTaskInDispatchBackoff == true`) — горячий цикл невозможен.
     - `Gate 18-3`: `QUOTA_RATE_LIMIT` (`HTTP 429` / `quota reached`), записанный даже до `runtimeBootInstant`, **остаётся в backoff** (`isTaskInDispatchBackoff == true`).
  3. **Прогон тестов в Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `mvn test -Dtest=ClaimServiceTest,ProjectFlowServiceTest,DennettAutonomyFalsificationTest` — **100% green**.
  4. **Пересборка бэкенда и живая проверка:**
     - Пересобрать `eneikproductionsys-backend-1` (`docker compose up -d --build backend`), проверить `UP`, диск `/` `< 70%`, и убедиться в логах, что после рестарта `eneik-factory-v2` не застревает на старом инфраструктурном cooldown.
  5. **Фиксация:** семантический коммит `fix(d007,d013): classify dispatch backoff failures and clear stale infra cooldown on boot` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §22. Work Order #20 (Механизм №22, P0 — ПРИНЯТО L1 `ac808adb` / `AESTHETIC_PASS` `c2fadeb6`, 2026-11-29 23:24 UTC)
- **Статус приёмки:** **ПРИНЯТО L1** — тесты `Gate 20-1..20-5` (`142/142 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живая верификация в `eneikproductionsys-backend-1` подтверждены: `BRANCH-GC` сохраняет 6 открытых суверенных PR `worker/*` (`0` ложных `Orphaned PR`), `Sovereign Judgment Reviewer` одобрил PR #2 (`ciStatus=success`) и обоснованно заблокировал PR #3 (`target/classes/*.class`), `doneTasks` выросло `2 -> 4`.

---

## §23. Work Order #21 (Механизм №23, P0 — ПРИНЯТО L1 `a2c93c12` / `AESTHETIC_PASS` `e0921993`, 2026-11-29 23:41 UTC)
- **Статус приёмки:** **ПРИНЯТО L1** — провайдерная изоляция аккаунтов в `WorkerExecutionRouter` (`isDeepSeekAccount` + `resolveDeepSeekTargetAccount`) и `DeepSeekApiClient.resolveApiKey` подтверждена заслонами `Gate 21-1..21-4` (`26/26 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живым рантаймом (`eneikproductionsys-backend-1` `UP`, `0` ложных `DeepSeek 401`/`api_blocked`, `doneTasks: 4 -> 5`, задача `56786839` -> PR #13). Неблокирующие замечания Эстетика `e0921993` (симметрия fallback `DEEPSEEK -> dispatchLocalAgyOnly`, переиспользование `isDeepSeekAccount`) зафиксированы отдельно, чтобы не нарушать квантование.

---

## §24. Work Order #22 (Механизм №24, P0 — ПРИНЯТО L1 `66d19af8` / `AESTHETIC_PASS` `044b5bec`, 2026-11-30 00:02 UTC)
- **Статус приёмки:** **ПРИНЯТО L1** — ограниченный 1-шаговый greenfield retry в `DeepSeekWorktreeExecutionEngine` (`greenfieldRetryUsed`, `MAX_DRAFT_ATTEMPTS = 3`, `filterSafeGreenfieldPaths`, расширение `declaredScope`, сохранение fail-fast барьера 4B `isCrossStackPoisonedScope`) покрыт `Gate 22-1..22-4` (`27/27 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и верифицирован в живом `eneikproductionsys-backend-1` (`UP`, диск `69%`, `0` ошибок старта; дополнительно подтверждено авто-восстановление `8/8 remotecli3..10` из `api_blocked` в `idle` после истечения 30m cooldown WO #21). Неблокирующие замечания Эстетика `044b5bec` (вычитание дублей в `filterSafeGreenfieldPaths`, избежание мутации `TaskEntity.fileScope`) учтены в отдельном неблокирующем долге гигиены.

---

## §25. Work Order #23 (Механизм №25, P0 — ПРИНЯТО L1 `fa58f964` / `AESTHETIC_PASS` `c4fd1768`, 2026-11-30 00:25 UTC)
- **Статус приёмки:** **ПРИНЯТО L1** — string-aware извлечение JSON (очистка ANSI CSI, line-anchored fences, сбалансированные `{...}` с учётом `inString`/`escaped`) и санитизация невалидных RFC 8259 backslash-экранирований в `DeepSeekPatchParser` / `LocalAgyOutputParser` покрыты `Gate 23-1..23-4` (`40/40 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и подтверждены в живом рантайме `eneikproductionsys-backend-1` (`UP`, диск `69%`): задача `36c3a33a-e0bd-4280-8771-4ac48f8cf9c8` (`docs/delivery/Internal.md`), ранее падавшая на парсинге JSON, в `00:20:20Z` чисто распарсилась с **draft #1**, прошла Popperian Severe Test и открыла **PR #14** (`0` ошибок парсинга).

---

## §26. Work Order #24 (Механизм №26, P1 — ПРИНЯТО L1 `2a3be3b5` / `AESTHETIC_PASS` `afedc783`, 2026-11-30 00:46 UTC)
- **Статус приёмки:** **ПРИНЯТО L1** — симметрия `LOCAL_AGY`-изоляции (`isLocalAgyAccount`/`resolveLocalAgyTargetAccount`, переиспользование `isDeepSeekAccount`), вычитание дублей в `filterSafeGreenfieldPaths` + перегрузка `FileScopeEnforcer.enforce(..., effectiveDeclaredScope)` без мутации `TaskEntity.fileScope`, и однопроходный парсинг `LocalAgyOutputParser`/`DeepSeekPatchParser` (`ParsedCandidate`) подтверждены заслонами `Gate 24-1..24-4` (`59/59 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живой верификацией в `eneikproductionsys-backend-1` (`UP`, диск `69%`, `0` ошибок; задача `56786839` -> `draft #1` -> **PR #15**, одобрен `Sovereign Judgment Reviewer`). Контур переведён в `AUDIT_READY` (`STANDBY_ESCALATION_ONLY`).
- **Квантование (`GEMINI.md §1`):** строго **ОДИН финальный такт вычитания шума и симметрии** в контуре `services/worker/` по сводным неблокирующим замечаниям Эстетика (`e0921993` + `044b5bec` + `c4fd1768`); никаких новых абстракций, никаких правок `LOCKED_AUTONOMY` и репозиториев продуктов. После приёмки WO #24 — перевод в `AUDIT_READY`.
- **Обязательные изменения L2 (только `services/worker/` и их тесты):**
  1. **Симметрия провайдерной изоляции (`WorkerExecutionRouter.java`, `DeepSeekApiClient.java` — долг `e0921993`):**
     - В `WorkerExecutionRouter` добавить симметричные `isLocalAgyAccount(AccountEntity)` и `resolveLocalAgyTargetAccount(AccountEntity)` (если `account` не `LOCAL_AGY`, выбирать `idle` `LOCAL_AGY`-аккаунт из `accountRepository`, иначе `null`); применять их в `dispatchLocalAgyOnly` (включая откат из `HYBRID` после `DeepSeekQuotaExhaustedException` / ошибки) и в ветке `LOCAL_AGY`/`LOCAL_AGY_CLI`, чтобы `DEEPSEEK`-аккаунты (особенно `api_blocked`) никогда не передавались в `localAgyEngine`.
     - В `DeepSeekApiClient.resolveApiKey` переиспользовать `WorkerExecutionRouter.isDeepSeekAccount(account)` вместо дубля проверки `"DEEPSEEK"`.
  2. **Вычитание дублей и отказ от in-place мутации `TaskEntity.fileScope` (`DeepSeekWorktreeExecutionEngine.java`, при необходимости перегрузка в `FileScopeEnforcer.java` — долг `044b5bec`):**
     - В `filterSafeGreenfieldPaths` убрать дублирующие проверки (`startsWith("/")`, `endsWith("/")`, `contains("..")`), уже покрытые циклом по `segments`, сохранив 100% семантики.
     - Убрать in-place мутацию `task.setFileScope(...)` и ручной `toJsonArrayString(...)` при greenfield-ретрае: передавать расширенный `declaredScope` в `FileScopeEnforcer` явно (сохранив совместимость с существующими тестами/моками `enforce(worktreePath, task)`, вызывая перегрузку с `effectiveScope` при расширении).
  3. **Устранение повторного прохода парсинга (`LocalAgyOutputParser.java`, `DeepSeekPatchParser.java` — долг `c4fd1768`):**
     - Удалить неиспользуемый `log` в `LocalAgyOutputParser`.
     - В `LocalAgyOutputParser.parse` исключить двойной вызов `extractJson` + `sanitizeJsonControlChars` + `readTree` (свести к одному проходу через `DeepSeekPatchParser`, сохранив публичный `sanitizeOutput(String)` и контракт `LazyTruncationDetectedException`).
  4. **Попперовские тесты-заслоны (`Gate 24-1..24-4`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 24-1`: при откате `HYBRID` с `DEEPSEEK`-аккаунта (квота/ошибка) в `localAgyEngine.dispatch` передаётся `idle` `LOCAL_AGY`-аккаунт (или `null` при их отсутствии), никогда не `DEEPSEEK`-аккаунт.
     - `Gate 24-2`: при greenfield-ретрае в `DeepSeekWorktreeExecutionEngine` исходный `task.getFileScope()` не мутируется, а `filterSafeGreenfieldPaths` по-прежнему блокирует `/abs`, `dir/`, `../escape`, `.git/config`.
     - `Gate 24-3`: `LocalAgyOutputParser.parse` выполняет извлечение/парсинг без повторного прохода `extractJson`, сохраняя `Gate 23-1..23-3` и `LazyTruncationDetectedException`.
     - `Gate 24-4`: `WorkerExecutionRouterTest`, `DeepSeekApiClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `LocalAgyOutputParserTest`, `DeepSeekPatchParserTest`, `DeepSeekPatchParserAntiTruncationTest`, `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`, пересборка `eneikproductionsys-backend-1`, `:8080/actuator/health = UP`, диск `< 70%`.
  5. **Фиксация:** семантический коммит `refactor(d003,d010): enforce LOCAL_AGY failover symmetry and subtract worker hygiene debts` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §27. Work Order #25 (Механизм №27, P0 — Срочный разблок автомержа суверенных PR `worker/<taskId>` в `AutoMergeService`: `D003` Леонелли + `D013` Runtime Drift + `D008` Поппер)
- **Приоритет:** **P0 (ВЫСШИЙ — `AUDIT_READY` СНЯТ, `ACTIVE_AUTONOMOUS_WORK_ORDER`)**.
- **Эмпирический факт сбоя в живом рантайме (`eneikproductionsys-backend-1`, `2026-11-30 01:39–02:54 UTC`):**
  - Воркеры DeepSeek на `eneik-factory-v2` стабильно открывают суверенные PR (`#15`, `#17`, `#18`, `#19`) на ветках `worker/<taskId>` (например, `worker/56786839-57f3-413b-ac62-cfba2758d4c9` и `worker/36c3a33a-e0bd-4280-8771-4ac48f8cf9c8`), и `Sovereign Judgment Reviewer` одобряет их (`ciStatus=success`).
  - Однако `AutoMergeService.java:1193-1200` проверяет владение PR исключительно legacy-методом `GitHubPullRequestService.matchesSessionToken(githubPr, reviewSession.getExternalSessionId())`, который ищет `externalSessionId` (`deepseek-<uuid>` / `local-agy-<uuid>`) внутри `headRef` (`worker/<taskId>`).
  - Живые логи `02:53:27Z` и `02:54:28Z`:
    - `AutoMergeService: Refusing to merge PR https://github.com/eneikdru/eneik-factory-v2/pull/19 because branch worker/56786839-57f3-413b-ac62-cfba2758d4c9 does not contain Jules session token deepseek-2f26a011-79ec-43d4-bc46-a929254f37d2`
    - `AutoMergeService: Refusing to merge PR https://github.com/eneikdru/eneik-factory-v2/pull/18 because branch worker/36c3a33a-e0bd-4280-8771-4ac48f8cf9c8 does not contain Jules session token deepseek-48b60013-fb80-4e48-a345-c8a47652b747`
  - В результате `review.ciStatus` сбрасывается в `owner_mismatch`, одобренный PR висит ~60 минут, затем `BranchGarbageCollectorService` закрывает его как `stagnated`, DeepSeek снова открывает новый PR — и конвейер крутится вхолостую уже > 2 часов (`doneTasks` замерло на `5`).
- **Квантование (`GEMINI.md §1`):** строго **ОДИН механизм за такт** — контракт владения PR для суверенных веток в `AutoMergeService` / `GitHubPullRequestService`. Не трогать `OpsAuditorService` (уйдёт в WO #26), `LOCKED_AUTONOMY` и репозитории продуктов.
- **Обязательные изменения L2:**
  1. **Единый предикат владения PR (`GitHubPullRequestService.java` + `AutoMergeService.java`):**
     - Добавить чистый, переиспользуемый static-метод (например, `GitHubPullRequestService.matchesSessionOrSovereignTaskOwnership(GitHubPullRequest pr, String externalSessionId, UUID taskId, String recordedPrUrl)` или аналогичный):
       - возвращает `true`, если выполняется классическое `matchesSessionToken(pr, externalSessionId)` (полная обратная совместимость), **ИЛИ**
       - если `externalSessionId` принадлежит суверенному воркеру (`deepseek-...` / `local-agy-...` / `sovereign-...`) **И** (ветка `pr.headRef()` соответствует `worker/<taskId>` / содержит `taskId.toString()` под префиксом `worker/`, **ИЛИ** `recordedPrUrl` точно совпадает с `pr.url()` при ветке `worker/...`), при строгом исключении closeout/чужих задач (`taskId` из `worker/<otherTaskId>` **обязан** отклоняться!).
     - Применить этот предикат в `AutoMergeService.java`:
       - **Точка 1 (`line 1193`):** гейт перед мержем (используя `githubPr`, `reviewSession.getExternalSessionId()`, `reviewTask != null ? reviewTask.getId() : reviewSession.getTaskId()`, `reviewSession.getPrUrl()`).
       - **Точка 2 (`line 1020`, `findMatchingSession`):** чтобы сопоставление открытых суверенных PR находило актуальную `JulesSessionEntity` (с приоритетом активной/последней сессии и точным `pr.url().equals(session.getPrUrl())` или совпадением `session.getTaskId()` для `worker/<taskId>`).
       - **Точка 3 (`line 2181`, `reconcileMergedGitHubPullRequests`):** чтобы уже смерженные суверенные PR `worker/<taskId>` также корректно сверялись (при сохранении `!GitHubPullRequestService.isCloseoutPr(pr)`).
     - Переиспользовать/согласовать правило разбора `worker/<uuid>` без дублирования магии (вычитание шума, Поточник `D010`).
  2. **Попперовские тесты-заслоны (`Gate 25-1..25-4`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 25-1 (Sovereign Merge Pass)`: одобренный PR с `headRef = "worker/<taskId>"`, `externalSessionId = "deepseek-<uuid>"` (и отдельно `"local-agy-<uuid>"`), `ciStatus = success` проходит ownership-гейт в `AutoMergeService` (НЕ получает `owner_mismatch`) и доходит до вызова merge.
     - `Gate 25-2 (Cross-Task Spoof Rejection, D006/D003)`: PR на ветке `worker/<OTHER_taskId>` для сессии задачи `<taskId>` **жёстко отклоняется** с `owner_mismatch` и НЕ мержится.
     - `Gate 25-3 (Legacy Jules Compatibility + Closeout Exclusion)`: legacy-ветки с токеном Jules по-прежнему работают, а `isCloseoutPr` по-прежнему исключён в `reconcileMergedGitHubPullRequests`.
     - `Gate 25-4 (Regression + Autonomy)`: профильные тесты `AutoMergeService*Test`, `GitHubPullRequestService*Test`, `BranchGarbageCollectorService*Test` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` `< 70%`, при необходимости `docker builder prune -f && docker image prune -f`).
     - Подтвердить `:8080/actuator/health = UP`, `0` ошибок `does not contain Jules session token` в живом логе, и реальное продвижение одобренных суверенных PR (`#18`, `#19` или следующих) к мержу на `eneik-factory-v2`.
  4. **Фиксация:** семантический коммит `fix(d003,d013): recognize sovereign worker/<taskId> branches in AutoMergeService ownership gate` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Статус приёмки WO #25 (§27):** **ПРИНЯТО L1 (`db618a62`, `AESTHETIC_PASS` `c6faac7b`, 2026-11-30 03:47 UTC)** — заслоны `Gate 25-1..25-4` (`80/80 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живой рантайм (`eneikproductionsys-backend-1` `UP`, `0` ошибок `does not contain Jules session token`, PR #19 смержен на GitHub, PR #20/#21 корректно реконсилированы) подтверждены.

---

## §28. P1 Work Order #26 (Механизм №28, `D003`/`D013`/`D008` — Батчинг evidence и устойчивый парсинг усечённого JSON в `OpsAuditorService`, 2026-11-30 03:47 UTC)
- **Эмпирический дефект (живой лог `03:00:04Z`, `03:30:09Z`):**
  - `OpsAuditorService.buildAuditPrompt(project, evidence)` отправляет **весь** накопленный список `evidence` в одном запросе `mlPredictionServiceClient.chatCritical(prompt, systemInstruction)` без ограничения размера батча и длины `reasoning`.
  - При большом числе осиротевших вишлистов/цепочек ответ LLM обрезается по лимиту токенов (`Unexpected end-of-input: expected close marker for Array`, `truncated 1836 chars`), после чего `parseDecisions(response)` отбрасывает **весь** ответ целиком (`treating as no action`), вводя очистку `dismissOrphanedWishlist` (`15c60406` и др.) в вечный цикл с нулевым прогрессом.
- **Философское основание (RAG):** `D003` (`RIGID_API_REFERENT` — граница контракта сериализации), `D013` (`RUNTIME_DRIFT` — гарантированный монотонный прогресс очереди без дедлока по лимиту вывода), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `OpsAuditorService.java`, без ручных правок продуктов):**
  1. **Ограниченный батчинг `evidence` и сжатие `reasoning` (`OpsAuditorService.java`):**
     - Разбивать список `evidence` на ограниченные батчи (`MAX_EVIDENCE_PER_BATCH`, например `5` элементов на один вызов `chatCritical(...)`), чтобы каждый JSON-ответ гарантированно укладывался в token budget.
     - В `buildAuditPrompt` явно требовать лаконичный `"reasoning"` (`<= 120` символов, без пересказа входного evidence).
  2. **Устойчивый структурный разбор завершённых решений при усечённом JSON (`parseDecisions`):**
     - Если `objectMapper.readTree(...)` падает на усечённом массиве `"decisions": [ ...`, извлекать **только полностью сформированные и синтаксически валидные** JSON-объекты решений из массива `"decisions"`, строго отбрасывая обрезанный хвостовой объект (без додумывания полей), с `WARN`-логом о частичном разборе (`parsed N complete decision(s) from truncated response`).
     - Если ответ пустой/не-JSON или не содержит ни одного полного валидного решения — возвращать `List.of()` (существующий whitelist инструментов и повторная проверка предусловий в БД сохраняются на 100%).
  3. **Попперовские тесты-заслоны (`Gate 26-1..26-4`, `OpsAuditorServiceTest` + `DennettAutonomyFalsificationTest`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 26-1 (Bounded Batching)`: при `> MAX_EVIDENCE_PER_BATCH` (например, `12`) элементах `evidence` `OpsAuditorService` вызывает `chatCritical` батчами (не более `MAX_EVIDENCE_PER_BATCH` элементов в одном промпте) и исполняет решения всех батчей.
     - `Gate 26-2 (Truncated JSON Recovery)`: при усечённом ответе `{"decisions": [ {valid1}, {valid2}, {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "trunc...` (без закрывающих `]}`) `parseDecisions` возвращает ровно `2` валидных решения, отбрасывая незавершённый 3-й элемент.
     - `Gate 26-3 (Malformed / Empty Safety)`: полностью некорректный/пустой ответ безопасно возвращает `List.of()` без исключений.
     - `Gate 26-4 (Regression + Autonomy)`: `OpsAuditorServiceTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  4. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` `< 70%`, при необходимости `docker builder prune -f && docker image prune -f`).
     - Подтвердить `:8080/actuator/health = UP` и в живых логах `OpsAuditorService` — `0` сбоев `failed to parse Gemini response as structured decisions` на цикле аудита.
  5. **Фиксация:** семантический коммит `fix(d003,d013): batch OpsAuditorService evidence and salvage complete decisions from truncated JSON` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидат в очередь после WO #26 (НЕ трогать в этом такте):** `DeepSeekPatchParser` `JsonEOFException` (`Unexpected end-of-input: was expecting closing quote for a string value`, зафиксировано `03:43:39Z` на `task 7d6c1e38`, попытка `6/32`).
- **Статус приёмки WO #26 (§28):** **ПРИНЯТО L1 (`bb80cedf`, `AESTHETIC_PASS` `451b2434`, 2026-11-30 04:08 UTC)** — `Gate 26-1..26-4` (`21/21 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живой рантайм (`eneikproductionsys-backend-1` `UP`, `0` ошибок `failed to parse Gemini`, `15` осиротевших вишлистов закрыто + созданы recovery-задачи) подтверждены. (Долг вычитания Эстетика `451b2434`: при следующем касании `OpsAuditorService` заменить ручной посимвольный сканер на потоковый `JsonParser`.)

---

## §29. P2 Work Order #27 (Механизм №29, `D003`/`D013`/`D008` — Явный `max_tokens`, детекция `finish_reason=length` и ограниченный ретрай усечённого вывода в `DeepSeekApiClient` / `DeepSeekWorktreeExecutionEngine`, 2026-11-30 04:08 UTC)
- **Эмпирический дефект (`03:43:39Z`, `task 7d6c1e38`, `attempt 6/32`):**
  - `DeepSeekApiClient.executeCall(...)` не передаёт `"max_tokens"` в JSON-payload (DeepSeek V3 `deepseek-chat` режется по умолчанию на `4096` выходных токенах вместо `8192`) и игнорирует `choiceNode.path("finish_reason")` (`"length"`).
  - При обрыве ответа по лимиту токенов `DeepSeekPatchParser.parse(...)` бросает необработанный `JsonEOFException` (`Unexpected end-of-input: was expecting closing quote for a string value`), который мгновенно валит всю сессию `DeepSeekWorktreeExecutionEngine` без рефлексивного сжатия (`search_replace` вместо полной перезаписи файлов).
- **Философское основание (RAG):** `D003` (`RIGID_API_REFERENT` — явный контракт выходного бюджета и `finish_reason`), `D013` (`RUNTIME_DRIFT` — предсказуемое восстановление без срыва сессии), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — защита от усечения вывода DeepSeek, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Явный `max_tokens` и детекция `finish_reason=length` (`DeepSeekApiClient.java`):**
     - В `executeCall(...)` передавать `"max_tokens"` (дефолт `8192`, с возможностью переопределения через `SystemSettingsService` ключ `deepseek_max_tokens`, валидированный `> 0`), сохраняя `BARCAN_TAG_ONTOLOGICAL_CACHE_PREFIX` byte-for-byte на offset `0`.
     - Читать `finishReason = choiceNode.path("finish_reason").asText("")`: если `"length".equalsIgnoreCase(finishReason)` или `patchParser.parse(...)` падает с `JsonEOFException`, логировать `WARN` (`model`, `finish_reason`, `completionTokens`) и бросать явное исключение `DeepSeekOutputTruncatedException` (новый компактный класс в пакете `services.worker.deepseek`, без лишних абстракций).
  2. **Ограниченный ретрай сжатия в `DeepSeekWorktreeExecutionEngine.java`:**
     - В цикле `Multiple Drafts` (`attempt < maxAttempts`) перехватывать `DeepSeekOutputTruncatedException`: передавать в `reflectionFeedback` краткую директиву («предыдущий JSON-ответ был усечён по лимиту токенов — используй компактные `search_replace`-патчи вместо полной перезаписи файлов и лаконичный `rationale`») и выполнять следующий draft в рамках уже существующего лимита `maxAttempts` (на финальной попытке пробрасывать исключение наружу, без расширения `maxAttempts`).
  3. **Попперовские тесты-заслоны (`Gate 27-1..27-4`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 27-1 (Explicit max_tokens)`: `DeepSeekApiClient` отправляет `"max_tokens": 8192` по умолчанию (и уважает настройку `deepseek_max_tokens`).
     - `Gate 27-2 (Truncation Detection)`: ответ с `"finish_reason": "length"` (или усечённый JSON `JsonEOFException`) детерминированно вызывает `DeepSeekOutputTruncatedException`.
     - `Gate 27-3 (Bounded Retry on Truncation)`: `DeepSeekWorktreeExecutionEngine` при `DeepSeekOutputTruncatedException` на draft #1 выполняет draft #2 с компактным `reflectionFeedback` и завершает задачу при валидном draft #2; при повторении на финальном draft пробрасывает ошибку.
     - `Gate 27-4 (Regression + Autonomy)`: `DeepSeekApiClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `DeepSeekPatchParserTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  4. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` `< 70%`, при необходимости `docker builder prune -f && docker image prune -f`).
     - Подтвердить `:8080/actuator/health = UP` и `0` необработанных `JsonEOFException` в живых логах `eneikproductionsys-backend-1`.
  5. **Фиксация:** семантический коммит `fix(d003,d013): set DeepSeek max_tokens and handle finish_reason=length truncation with bounded retry` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Статус приёмки WO #27 (`5bdbbcee`, `AESTHETIC_PASS` `81ed18cb`, 2026-11-30 04:29 UTC): НЕ ПРИНЯТО L1 (P0-регрессия в живом рантайме).**
  - Живые логи `eneikproductionsys-backend-1` (`04:21:24Z–04:27:14Z`) зафиксировали `12+` подряд `ERROR` на всех задачах `DeepSeekWorktreeExecutionEngine`: `Unknown setting key: deepseek_max_tokens` (`SystemSettingsService.requireDefinition:461`). Ключ `deepseek_max_tokens` не зарегистрирован в `SystemSettingsService.DEFINITIONS`, а `DeepSeekApiClientTest` мокировал `SystemSettingsService`, из-за чего дефект прошёл мимо юнит-тестов и обрушил 100% задач DeepSeek в exponential backoff.

### §29.1. P0 Work Order #27-HOTFIX (Завершение Механизма №29, `D003`/`D013`/`D008` — Регистрация `deepseek_max_tokens` и заслон реального реестра `SystemSettingsService`, 2026-11-30 04:29 UTC)
- **Обязательные изменения L2 (строго 1 механизм — закрыть P0-регрессию `5bdbbcee`, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Регистрация ключа в `SystemSettingsService.java`:**
     - В `SystemSettingsService.DEFINITIONS` (блок `deepseek_*`, строки 596–606) добавить `definitions.put("deepseek_max_tokens", plain("deepseek_max_tokens", "DEEPSEEK_MAX_TOKENS", "deepseek.max-tokens"));`.
  2. **Попперовские тесты-заслоны без мока реестра (`Gate 27-5..27-6`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 27-5 (Real Registry Contract)`: проверить `DeepSeekApiClient.resolveMaxTokens()` с **реальным** экземпляром `SystemSettingsService` (без `Mockito.mock` на `effectiveValue`), подтвердив отсутствие `Unknown setting key: deepseek_max_tokens` и возврат `8192` по умолчанию.
     - `Gate 27-6 (DeepSeek Settings Registry Guard + Regression + Autonomy)`: проверить, что все ключи `deepseek_*`, читаемые `DeepSeekApiClient` (`deepseek_api_key`, `deepseek_base_url`, `deepseek_fallback_url`, `deepseek_fallback_api_key`, `deepseek_chat_model`, `deepseek_reasoner_model`, `deepseek_max_tokens`), зарегистрированы в реальном `SystemSettingsService`, плюс `DeepSeekApiClientTest`, `DeepSeekWorktreeExecutionEngineTest`, `DeepSeekPatchParserTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация (анти-зеркало Витгенштейна):**
     - Выполнить `docker compose up -d --build backend` (диск `/` `< 70%`, при необходимости `docker builder prune -f && docker image prune -f`).
     - После старта проверить `:8080/actuator/health = UP` и живые логи на реальном цикле оркестрации: **`0` ошибок `Unknown setting key: deepseek_max_tokens`** и **`0` необработанных `JsonEOFException`**.
  4. **Фиксация:** семантический коммит `fix(d003,d013): register deepseek_max_tokens in SystemSettingsService and add real-registry contract test` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Статус приёмки WO #27 + P0 WO #27-HOTFIX (§29/§29.1):** **ПРИНЯТО L1 (`5bdbbcee` + `f930d53b`, `AESTHETIC_PASS` `c78206d5`, 2026-11-30 04:48 UTC)** — `Gate 27-1..27-6` (`28/28 green`, `DennettAutonomyFalsificationTest` `6/6 green`) и живой рантайм (`eneikproductionsys-backend-1` `UP`, `0` ошибок `Unknown setting key`, `0` `JsonEOFException`, `PR #43/#44`, боевое срабатывание `finish_reason=length, completionTokens=8192` с ограниченным ретраем на `7d6c1e38`) подтверждены. Контур переведён в `AUDIT_READY`.

---

## §30. P0 Work Order #28 (Механизм №30, `D006`/`D013`/`D008` — Устранение `git add -f .` и физический заслон против коммита сборочных артефактов `target/` в `GitWorktreeExecutionManager.commit`, 2026-11-30 06:08 UTC)
- **Эмпирический дефект (автономный патруль L1 `06:05 UTC`, живые логи `eneikproductionsys-backend-1` за 2ч):**
  - **100% отказ ревью (`123` из `123` PR заблокированы `Sovereign Judgment Reviewer`, `0` одобрено):** каждый PR воркера содержит скомпилированные артефакты Maven в `target/` (`target/classes/application.properties`, `target/classes/db/migration/...sql`, `target/maven-status/...`, `target/test-classes/...class`).
  - **Первопричина в станке (`GitWorktreeExecutionManager.java:492-493`):** после прогона `LocalVerificationRunner` (`mvn test`) в эфемерном worktree вызывается `worktreeManager.commit(worktreePath, ...)`, который выполняет **`git add -f .`**. Флаг `-f` (`--force`) принудительно игнорирует `.gitignore` и затягивает в коммит весь `target/` (а в greenfield-репозитории без `.gitignore` даже обычный `git add .` затягивает `target/`).
  - **Каскадный эффект:** `123` отклонённых PR → `failed=227` → `OpsAuditorService` плодит цепочки `Recovery: Recovery:...` → `BranchGarbageCollectorService` закрывает >100 PR → `AutoMergeService` выжигает GitHub API rate limit (`91x`) и уходит в `AUTOMERGE_PROCESSING` `135–148s` (`runtime_stall: 189x`), прогресс продукта `eneik-factory-v2` заморожен на `done=6`.
- **Философское основание (RAG):** `D006` (`JOSEPH_RAZ_EXCLUSIONARY_REASON` — жёсткий запрет на попадание сборочного шума в продуктовый коммит), `D013` (`RUNTIME_DRIFT` — Workspace Hygiene Flush уровня 2 перед коммитом), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `GitWorktreeExecutionManager.commit`, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Убрать `git add -f .` и внедрить детерминированную фильтрацию сборочных артефактов (`GitWorktreeExecutionManager.java`):**
     - Заменить `git add -f .` на `git add -A` (уважать `.gitignore`, никогда не использовать `-f` на корне `.`).
     - Перед коммитом гарантировать, что сборочные/временные директории и бинарники (`target/`, `**/target/`, `build/`, `.gradle/`, `node_modules/`, `.next/`, `dist/`, `out/`, `coverage/`, `playwright-report/`, `test-results/`, `__pycache__/`, `.pytest_cache/`, `.m2-cache/`, `*.class`) **никогда не попадают в индекс**, даже если в greenfield-репозитории отсутствует `.gitignore` (через исключающие pathspec `git add -A -- . ':(exclude)target' ...` и/или `git reset -- ...` / удаление неотслеживаемых сборочных директорий до индексации; при этом `.eneik/records/` и легитимный исходный код сохраняются, а существующие отслеживаемые файлы не повреждаются).
     - Если после исключения сборочного мусора индекс пуст (`git diff --cached --quiet` возвращает `0`), бросать явное исключение с диагностикой (`No source changes to commit after excluding build artifacts`), не создавая пустой/битый коммит.
  2. **Попперовские тесты-заслоны (`Gate 28-1..28-4` в `GitWorktreeExecutionManagerTest.java` + `DennettAutonomyFalsificationTest`, без префиксов `Gate XX-Y` в именах Java-методов, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `Gate 28-1 (Respect .gitignore)`: в репозитории с `.gitignore` (`target/`), создание `target/classes/App.class` + `src/main/java/App.java` и вызов `commit(...)` коммитит **только** `src/main/java/App.java`; `target/` отсутствует в `git show --name-only HEAD`.
     - `Gate 28-2 (Greenfield Repo Without .gitignore)`: в репозитории **без `.gitignore`** создание `target/classes/application.properties`, `target/test-classes/FooTest.class`, `node_modules/pkg/index.js`, `__pycache__/a.pyc` рядом с `src/main/java/App.java` и вызов `commit(...)` коммитит **только** `src/main/java/App.java` (`0` файлов из `target/`, `node_modules/`, `__pycache__/`, `*.class`).
     - `Gate 28-3 (Only Build Artifacts Fails Cleanly)`: если в worktree появились только файлы внутри `target/` и ни одного исходного файла, `commit(...)` бросает исключение и не коммитит `target/`.
     - `Gate 28-4 (Regression + Autonomy)`: `GitWorktreeExecutionManagerTest`, `DeepSeekWorktreeExecutionEngineTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация (анти-зеркало Витгенштейна):**
     - Проверить диск `/` (`< 70%`, при необходимости очистить кэш/мусор Docker), выполнить `docker compose up -d --build backend`.
     - Подтвердить `:8080/actuator/health = UP` и на новых PR в живых логах `eneikproductionsys-backend-1` — **`0` блокировок `Sovereign Judgment Reviewer` по причине `commits generated build artifacts under target/`** на новых коммитах после пересборки.
  4. **Фиксация:** семантический коммит `fix(d006,d013): remove git add -f and exclude generated build artifacts in GitWorktreeExecutionManager.commit` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #28 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope` (154x `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` блокирует greenfield Java+Python задачи с `scripts/*.py` при наличии `pom.xml`, уводя проект в `BLOCKED_BY_TASK`).
  2. `DeepSeekWorktreeExecutionEngine.dispatch:287`: обернуть `worktreeManager.applyPatches(...)` (`Search block not found`, 231x за 2ч) в `try/catch` внутри цикла `Multiple Drafts` для рефлексивного ретрая вместо немедленного backoff.
  3. `OpsAuditorService`: дедупликация префикса `Recovery:` (предотвращение `Value too long for column TITLE VARCHAR(80)`).
- **Статус приёмки WO #28 (§30):** **ПРИНЯТО L1 (`03f61fcf`, `AESTHETIC_PASS` `0549d132`, 2026-11-30 06:27 UTC)** — `git add -f .` убран, `unstageExcludedBuildArtifacts` + fail-fast при пустом индексе и сохранение `.eneik/records/` верифицированы (`25/25 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP` (`0` `ERROR` после рестарта; живое подтверждение на новых PR произойдёт после сброса окна GitHub API rate limit).

---

## §31. P1 Work Order #29 (Механизм №31, `D002`/`D008`/`D013` — Учёт `declaredScope` в `DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope` для полиглотных greenfield-задач, 2026-11-30 06:27 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1`, `154x` за 2ч):**
  - В `DeepSeekWorktreeExecutionEngine.java:233,537-588` метод `isCrossStackPoisonedScope(response.missingFiles(), repoFiles)` классифицирует любой отсутствующий файл `*.py` / `*.go` / `*.rs` в репозитории с `pom.xml` / `*.java` (и `0` существующих файлов целевого стека) как `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`, **не проверяя `declaredScope` самой задачи**.
  - В результате полиглотные greenfield-задачи (например, Java+Python задачи в `eneik-factory-v2`, в чьём `file_scope` явно заданы `scripts/*.py`) блокируются на входе, лишаются 1-шагового greenfield retry (`Механизм №24`) и переводят проект в `BLOCKED_BY_TASK` (`7 blocked`).
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — ложная классификация авторизованного скоупа как отравленного), `D013` (`RUNTIME_DRIFT` — пропускная способность полиглотных greenfield-задач без ослабления защиты от реальных галлюцинаций), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `DeepSeekWorktreeExecutionEngine.isCrossStackPoisonedScope`, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Учёт `declaredScope` в `isCrossStackPoisonedScope` (`DeepSeekWorktreeExecutionEngine.java`):**
     - Добавить перегрузку `public static boolean isCrossStackPoisonedScope(List<String> missingFiles, List<String> repoFiles, List<String> declaredScope)` и вызывать её в `dispatch(...)` (`isCrossStackPoisonedScope(response.missingFiles(), repoFiles, declaredScope)`), сохранив существующую 2-аргументную перегрузку `isCrossStackPoisonedScope(missingFiles, repoFiles)` как делегат с `List.of()` для обратной совместимости.
     - Если отсутствующий файл чужого стека (`.py`, `.go`, `.rs`, `.java`) **явно разрешён** в `declaredScope` (точное совпадение нормализованного пути `trim`, `\` → `/`, без ведущего `./`, либо совпадение по объявленному в `declaredScope` каталогу/префиксу), **не считать** такой файл признаком cross-stack poisoning — пропускать задачу в ограниченный 1-шаговый greenfield retry (`Механизм №24`).
     - Если хотя бы один отсутствующий файл чужого стека **не входит** в `declaredScope` (или `declaredScope` пуст) — сохранять прежнее строгое поведение (`return true`, `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`), 100% сохраняя защиту Механизма №13 (4B).
  2. **Попперовские тесты-заслоны (`DeepSeekWorktreeExecutionEngineTest.java` + `DennettAutonomyFalsificationTest`, чисто поведенческие имена методов без префиксов `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1 (Authorized Polyglot Greenfield): при `repoFiles = ["pom.xml", "src/main/java/App.java"]`, `declaredScope = ["scripts/benchmark.py"]` и `missingFiles = ["scripts/benchmark.py"]` `isCrossStackPoisonedScope(...)` возвращает `false`, а `dispatch(...)` выполняет 1-шаговый greenfield retry вместо `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`.
     - Тест 2 (Unauthorized Foreign Stack Still Poisoned): при тех же `repoFiles`, `declaredScope = ["src/main/java/App.java"]` (или пустом) и `missingFiles = ["scripts/benchmark.py"]` `isCrossStackPoisonedScope(...)` возвращает `true` и блокирует задачу как `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT`.
     - Тест 3 (Mixed Scope — One Authorized, One Hallucinated): при `declaredScope = ["scripts/benchmark.py"]` и `missingFiles = ["scripts/benchmark.py", "hallucinated/other.py"]` возвращает `true`.
     - Тест 4 (Regression + Autonomy): `DeepSeekWorktreeExecutionEngineTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` `< 70%`, при необходимости `docker builder prune -f && docker image prune -f`).
     - Подтвердить `:8080/actuator/health = UP` и `0` `ERROR` в живых логах `eneikproductionsys-backend-1` после старта.
  4. **Фиксация:** семантический коммит `fix(d002,d013): allow declared polyglot scope paths in isCrossStackPoisonedScope` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #29 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine.dispatch:287`: обернуть `worktreeManager.applyPatches(...)` (`Search block not found`, `231x` за 2ч) в `try/catch` внутри цикла `Multiple Drafts` для рефлексивного ретрая вместо немедленного backoff.
  2. `OpsAuditorService`: дедупликация префикса `Recovery:` (предотвращение `Value too long for column TITLE VARCHAR(80)`).
- **Статус приёмки WO #29 (§31):** **ПРИНЯТО L1 (`f8d69968`, `AESTHETIC_PASS` `d115e3cf`, 2026-11-30 06:45 UTC)** — 3-аргументная перегрузка `isCrossStackPoisonedScope(missingFiles, repoFiles, declaredScope)` внедрена и покрыта 3 поведенческими заслонами (`19/19 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP` (`0` срабатываний `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` после старта).

---

## §32. P1 Work Order #30 (Механизм №32, `D002`/`D008`/`D013` — Рефлексивный ретрай `applyPatches` в `DeepSeekWorktreeExecutionEngine.dispatch` при `Search block not found`, 2026-11-30 06:45 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1`, `231x` за 2ч и `2x` сразу после рестарта `06:39:44Z`/`06:39:55Z` на задачах `ec54bdda` и `85fc812b`):**
  - В `DeepSeekWorktreeExecutionEngine.java:287` вызов `worktreeManager.applyPatches(worktreePath, response.files())` не обёрнут в `try/catch` внутри цикла `Multiple Drafts`.
  - При `IllegalArgumentException: Search block not found in file 'pom.xml': [...]` исключение мгновенно обрывает весь `dispatch(...)` на 1-й попытке, не откатывает частично применённые патчи в worktree, не даёт модели шанса исправить search-блок на следующем драфте и отправляет задачу в 60-минутный backoff `ClaimService` (`WORKER_EXECUTION_FAILURE`).
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — откат полуприменённого worktree и перевод ошибки патча в управляемый цикл рефлексии), `D013` (`RUNTIME_DRIFT` — устранение 60-минутных холостых backoff-циклов), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `DeepSeekWorktreeExecutionEngine`, без ручных правок продуктов, `LOCKED_AUTONOMY` и без эфемерных тегов `WO #30` / `Mechanism #32` в javadoc):**
  1. **Рефлексивная обработка ошибок `applyPatches` через отдельный helper (без усложнения вложенности `dispatch(...)`):**
     - Вынести применение патча в компактный private helper (например, `applyPatchesWithRollback(...)`), который вызывает `worktreeManager.applyPatches(worktreePath, response.files())` и при `IllegalArgumentException` откатывает worktree (`fileScopeEnforcer.rollbackWorktree(worktreePath)`), возвращая текст ошибки патча.
     - В цикле `Multiple Drafts`: при ошибке патча проверять `antiLoopDetector.isLoopDetected(response.rawContent(), "PATCH_APPLY_ERROR:" + truncateLogs(patchError, 200))` (при детекции цикла — фиксировать `DUHEM_QUINE_LOOP_DETECTED` и выходить `break`); иначе формировать `reflectionFeedback` с текстом ошибки патча и инструкцией скорректировать `search`-якорь по реальному содержимому файла (или использовать полную замену `content`), обновлять `session.setLastProgressAt(Instant.now())` и переходить к следующему драфту (`continue`).
     - Если все `maxAttempts` исчерпаны ошибками патча — корректно завершать сессию честным `WorkerDispatchResult.failed(...)` с причиной ошибки патча (без необработанного `IllegalArgumentException` и с чистым worktree).
  2. **Попперовские тесты-заслоны (`DeepSeekWorktreeExecutionEngineTest.java` + `DennettAutonomyFalsificationTest`, чисто поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: `applyPatches` бросает `IllegalArgumentException("Search block not found in file 'pom.xml'...")` на драфте #1 → вызывается `rollbackWorktree(worktreePath)`, ошибка попадает в `reflectionFeedback` драфта #2, драфт #2 успешно проходит верификацию и открывает PR.
     - Тест 2: повторяющаяся идентичная ошибка `applyPatches` останавливается через `antiLoopDetector` (`DUHEM_QUINE_LOOP_DETECTED`) без выжигания оставшихся попыток.
     - Тест 3: исчерпание всех `maxAttempts` на `applyPatches` возвращает честный `WorkerDispatchResult.failed(...)` с причиной ошибки патча и откатом worktree.
     - Тест 4: `DeepSeekWorktreeExecutionEngineTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Проверить диск `/` (`< 70%`, при необходимости очистить Docker-кэш/образы), выполнить `docker compose up -d --build backend`.
     - Подтвердить `:8080/actuator/health = UP` и отсутствие необработанных `DeepSeekWorktreeEngine: error executing task ... Search block not found` в живых логах `eneikproductionsys-backend-1` после старта.
  4. **Фиксация:** семантический коммит `fix(d002,d013): handle applyPatches failures via reflective retry and rollback in DeepSeekWorktreeExecutionEngine` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #30 (НЕ трогать в этом такте):**
  1. `OpsAuditorService`: дедупликация префикса `Recovery:` (предотвращение `Value too long for column TITLE VARCHAR(80)`).
  2. `JulesDispatchService`: диагностика цикла `Sovereign PR review: original task ... has NOT passed the quality gate; Leaving pending_review` (`6x` в `06:39Z`).
- **Статус приёмки WO #30 (§32):** **ПРИНЯТО L1 (`94ea7563`, `AESTHETIC_PASS` `2032612a`, 2026-11-30 07:06 UTC)** — `applyPatchesWithRollback(...)` и рефлексивный ретрай внедрены (`22/22 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP`. **Живое подтверждение в рантайме:** на задаче `05935b73-e755-486c-9db7-720ab01e6db7` в `07:02:55Z` драфт `#2/3` поймал `Search block not found in file 'pom.xml'`, откатил worktree, передал фидбек в драфт `#3`, и в `07:03:32Z` задача успешно прошла `Popperian Severe Test` и открыла PR `#199` без 60-минутного backoff.

---

## §33. P1 Work Order #31 (Механизм №33, `D003`/`D008`/`D002` — Дедупликация префикса `Recovery:` и лимит `VARCHAR(80)` в `OpsAuditorService`, 2026-11-30 07:06 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1`, `07:00:14.669Z`):**
  - В `OpsAuditorService.java:718` строка `recovery.setTitle("Recovery: " + failedTask.getTitle())` на каждом повторном восстановлении провалившейся recovery-задачи дописывает ещё один `"Recovery: "` (`'Recovery: Recovery: Recovery: Recovery: Recovery: Recovery: Data Schema (3e433e...'`, 82 символа).
  - При превышении `TITLE CHARACTER VARYING(80)` БД бросает `SQL 22001` (`SqlExceptionHelper: Value too long for column "TITLE CHARACTER VARYING(80)"`), срывая весь цикл `OpsAuditorService` для проекта (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`).
- **Философское основание (RAG):** `D003` (`RIGID_API_REFERENT` — соблюдение жёсткого контракта схемы `tasks.title VARCHAR(80)`), `D002` (`INVALID_STATE` — запрет рекурсивного накопления префикса в заголовке задачи), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `OpsAuditorService`, точечно без лишних абстракций, без эфемерных тегов `WO #31` в javadoc, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Нормализация заголовка recovery-задачи (`OpsAuditorService.java`):**
     - Вынести формирование заголовка в компактный package-private/static метод `buildRecoveryTitle(String originalTitle)` с константами `RECOVERY_TITLE_PREFIX = "Recovery: "` и `MAX_TASK_TITLE_LENGTH = 80`.
     - Если `originalTitle` пуст/`null` — использовать `"Unnamed task"`. Срезать все ведущие повторения префикса `Recovery:` (case-insensitive, с пробелами, например `(?i)^(recovery:\s*)+`), добавить ровно один префикс `"Recovery: "` и при превышении 80 символов обрезать строго до `<= 80` символов (`substring(0, MAX_TASK_TITLE_LENGTH).trim()`).
     - Использовать `recovery.setTitle(buildRecoveryTitle(failedTask.getTitle()))` в `createTargetedRecoveryTask(...)` (`OpsAuditorService.java:718`).
  2. **Попперовские тесты-заслоны (`OpsAuditorServiceTest.java` + `DennettAutonomyFalsificationTest`, чисто поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: `buildRecoveryTitle("Recovery: Recovery: Recovery: Data Schema (3e433e)")` возвращает ровно `"Recovery: Data Schema (3e433e)"` (дедупликация, включая смешанный регистр/пробелы).
     - Тест 2: длинный заголовок (`>= 80` символов, с префиксом или без) всегда возвращает строку длиной `<= 80` символов с единственным ведущим `"Recovery: "`.
     - Тест 3: сквозной вызов создания recovery-задачи в `OpsAuditorService` для задачи, чей заголовок уже начинается с `"Recovery: Recovery: ..."`, сохраняет `TaskEntity` с дедуплицированным заголовком длиной `<= 80`.
     - Тест 4: `OpsAuditorServiceTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` и при необходимости `docker builder prune -f && docker image prune -f`).
     - Подтвердить `:8080/actuator/health = UP` и `0` ошибок `Value too long for column "TITLE CHARACTER VARYING(80)"` в живых логах `eneikproductionsys-backend-1` после старта.
  4. **Фиксация:** семантический коммит `fix(d003,d002): deduplicate Recovery prefix and cap task title length in OpsAuditorService` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #31 (НЕ трогать в этом такте):**
  1. `JulesDispatchService`: диагностика цикла `Sovereign PR review: original task ... has NOT passed the quality gate; Leaving pending_review` (`7x` в `06:59Z`).
- **Статус приёмки WO #31 (§33):** **ПРИНЯТО L1 (`40c270dd`, `AESTHETIC_PASS` `05a724cd`, 2026-11-30 07:25 UTC)** — `buildRecoveryTitle(...)` внедрён и покрыт 3 поведенческими заслонами (`24/24 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP` (`0` ошибок `TITLE CHARACTER VARYING(80)` после старта).

---

## §34. P1 Work Order #32 (Механизм №34, `D002`/`D008`/`D013` — Запрет входа и бесконечного цикла `Leaving pending_review` при `!isQualityGatePassed()` в `JulesDispatchService`, 2026-11-30 07:25 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1`, `07:17:17Z..07:17:24Z`, `8x` за 7 сек на задачах `fac76734`, `05935b73`, `30e1d4a9`, `82cbddfd`, `4734fe7b`, `bba87554`, `286fd5de`, `bc21624f`):**
  - В `JulesDispatchService.java:2449-2482` после `claimService.complete(task.getId())` (который при `!task.isQualityGatePassed()` переводит задачу в `queued`/`blocked`) код не перечитывает задачу и безусловно перезаписывает её статус обратно на `TaskStatus.pending_review` (`!task.isTerminal()` истинно для `queued`/`blocked`).
  - Далее `dispatchSovereignPrReviewBatch` (`JulesDispatchService.java:4227-4295`) на каждом тике для всех 8 застрявших задач вызывает GitHub `fetchDiffText(...)` и LLM `judgmentAgentClient.judgeAsText(...)`, после чего `applySovereignReviewVerdictToTask:4485` логирует `ERROR ... has NOT passed the quality gate; Leaving pending_review.` и оставляет их в `pending_review` навечно (зомби-цикл сжигания LLM-квоты).
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет перезаписи `queued`/`blocked` в `pending_review` и эвакуация невалидного `pending_review` до LLM), `D013` (`RUNTIME_DRIFT` — устранение бесконечного сжигания квоты Sovereign Judgment Reviewer), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`) при 100% сохранении Charter Pattern #12 (механический гейт не обходится).
- **Обязательные изменения L2 (строго 1 механизм — `JulesDispatchService`, минимальный точечный заслон без дублирования логики статусов и без эфемерных тегов `WO #32` в javadoc, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Охрана входа в `pending_review` (`JulesDispatchService.java:2449-2482`):**
     - После `claimService.complete(task.getId())` перечитать актуальное состояние задачи из `taskRepository.findById(task.getId()).orElse(task)`.
     - Если `!task.isQualityGatePassed()`: **не** переводить задачу в `pending_review` и **не** вызывать `executeCodeReview(...)`. Если `claimService.complete` уже перевёл задачу в `queued`/`blocked` — сохранить это состояние; если активного claim не было и задача осталась в `claimed` — перевести её через единый helper `requeueOrBlockUnverifiedTask(UUID taskId)` (см. п.2).
  2. **Эвакуация застрявших `!isQualityGatePassed()` задач до GitHub/LLM (`JulesDispatchService.java:4233-4250`):**
     - Добавить компактный транзакционный helper `@Transactional(propagation = Propagation.REQUIRES_NEW) public void requeueOrBlockUnverifiedTask(UUID taskId)` (вызывается через `targetProxy`): перечитывает задачу, если не терминальная и `!isQualityGatePassed()`, увеличивает `retryCount` (`retryCount >= 3` → `blocked`, иначе → `queued`), выставляет ясный `julesDispatchStatus` и сохраняет.
     - В `dispatchSovereignPrReviewBatch` **до** `fetchDiffText` и `judgmentAgentClient.judgeAsText`: при `!task.isQualityGatePassed()` вызывать `targetProxy.requeueOrBlockUnverifiedTask(task.getId())`, логировать предупреждение и делать `continue;` (0 сетевых/LLM-вызовов). Защиту в `applySovereignReviewVerdictToTask:4485` сохранить как defense in depth.
  3. **Попперовские тесты-заслоны (`JulesDispatchServiceTest` / целевой тест + `DennettAutonomyFalsificationTest`, чисто поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: когда `claimService.complete` отклоняет задачу по quality gate (`isQualityGatePassed() == false`, статус `queued`), обработка `pr_opened` **не** перезаписывает её статус на `pending_review`.
     - Тест 2: `dispatchSovereignPrReviewBatch` для задачи в `pending_review` с `isQualityGatePassed() == false` **не** вызывает `fetchDiffText` и `judgmentAgentClient.judgeAsText`, а переводит задачу в `queued` (при `retryCount < 3`, инкрементируя `retryCount`) или `blocked` (при `retryCount >= 3`).
     - Тест 3: задача с `isQualityGatePassed() == true` проходит `dispatchSovereignPrReviewBatch` штатно.
     - Тест 4: `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  4. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` (проверить диск `/` и при необходимости очистить Docker-кэш/образы).
     - Подтвердить `:8080/actuator/health = UP` и `0` повторяющихся ошибок `has NOT passed the quality gate; a reviewer verdict alone cannot approve it. Leaving pending_review` в живых логах `eneikproductionsys-backend-1` после старта.
  5. **Фиксация:** семантический коммит `fix(d002,d013): guard pending_review entry and evict unverified tasks before sovereign PR review` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Статус приёмки WO #32 (§34):** **ПРИНЯТО L1 (`c06fe55d`, `AESTHETIC_PASS` `5b2eef72`, 2026-11-30 07:56 UTC)** — заслон входа в `pending_review` и эвакуация до GitHub/LLM внедрены (`113/113 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP`. **Живое подтверждение в рантайме:** `0` ошибок `Leaving pending_review` (против `8x` за 7 сек до фикса) и `46` эвакуаций непроверенных задач до LLM.

---

## §35. P1 Work Order #33 (Механизм №35, `D002`/`D008`/`D013` — Закрытие отклонённых `pr_opened`-сессий при провале quality gate в `JulesDispatchService`, 2026-11-30 07:56 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1` за 7 мин после WO #32, `Replaying_stranded_pr_opened = 64x`, трасса `05935b73-e755-486c-9db7-720ab01e6db7`):**
  - В `07:47:40Z` WO #32 эвакуировал `05935b73` в `queued (retryCount=1)`, но старая сессия `52e684cc` (`deepseek-a49fe98b`, PR `#199`) осталась в БД со статусом `"pr_opened"`.
  - В `07:49:14Z` и `07:51:03Z` `ClaimService` заново выдал задачу воркерам (`remotecli9`, `deepseek-worker-5`), но `JulesDispatchService` отклонил реальный диспатч (`already dispatched (status: pr_opened), skipping duplicate`), а `replayStrandedPrOpenedWorkflows` (`:2312-2339`) в `07:49:38Z`, `07:51:38Z`, `07:52:38Z`, `07:53:38Z`, `07:54:38Z` переиграл тот же старый PR `#199`, вхолостую сжёг все 3 ретрая и перевёл задачу в `blocked` без единой реальной повторной попытки.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет на сохранение живого статуса `"pr_opened"` у отклонённой quality gate сессии), `D013` (`RUNTIME_DRIFT` — устранение зомби-реплея и ложного `skipping duplicate` для перепоставленных задач), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `JulesDispatchService`, точечно без лишних обёрток и без эфемерных тегов `WO #33` в javadoc, без ручных правок продуктов и `LOCKED_AUTONOMY`):**
  1. **Закрытие отклонённых `pr_opened`-сессий (`JulesDispatchService.java`):**
     - В `handlePrOpenedWorkflow(session)` (`:2458-2468`) на ветке `!task.isQualityGatePassed()`: переводить текущую сессию в терминальный статус `"failed"` (`session.setStatus("failed"); julesSessionRepository.save(session);`) до `return;`, чтобы `replayStrandedPrOpenedWorkflows` не переигрывал её повторно.
     - В `requeueOrBlockUnverifiedTask(UUID taskId)` (`:4443-4464`): вместе с переводом задачи в `queued`/`blocked` закрывать все её открытые `"pr_opened"` сессии (`julesSessionRepository.findByTaskId(taskId)` → для `"pr_opened".equals(s.getStatus())` выставлять `"failed"` и сохранять), чтобы перепоставленная задача могла быть реально диспатчена новому воркеру.
     - Попутно (неблокирующее замечание Эстетика `5b2eef72`): в затронутых строках заменить FQN `com.eneik.production.models.persistence.TaskStatus` на короткий импорт `TaskStatus`.
  2. **Попперовские тесты-заслоны (`JulesDispatchServiceTest.java` + `DennettAutonomyFalsificationTest`, поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: `handlePrOpenedWorkflow` при `!task.isQualityGatePassed()` переводит `session.status` из `"pr_opened"` в `"failed"` и сохраняет сессию.
     - Тест 2: `requeueOrBlockUnverifiedTask(taskId)` переводит открытые `"pr_opened"` сессии задачи в `"failed"` (оставляя уже терминальные/другие статусы нетронутыми) и переводит задачу в `queued`/`blocked`.
     - Тест 3: `JulesDispatchServiceTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` и `docker builder prune -f && docker image prune -f` (удерживать диск `/` строго `< 70%`).
     - Подтвердить `:8080/actuator/health = UP` и отсутствие повторяющихся циклов `Replaying stranded pr_opened workflow` / `already dispatched (status: pr_opened), skipping duplicate` для отклонённых unverified задач в живых логах `eneikproductionsys-backend-1`.
  4. **Фиксация:** семантический коммит `fix(d002,d013): retire pr_opened sessions when task fails quality gate` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #33 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine`: обработка `DeepSeek output truncated (finish_reason=length, completionTokens=8192)` (`14x` за 7 мин) через рефлексивный ретрай с компактным форматом патча.
  2. `TocAnomalyDetector`: троттлинг спама `STALL_DETECTED` (`898x` за 7 мин, каждые 250мс на `AUTOMERGE_PROCESSING`).
- **Статус приёмки WO #33 (§35):** **ПРИНЯТО L1 (`b3fe8565`, `AESTHETIC_PASS` `8d66b5d1`, 2026-11-30 08:21 UTC)** — закрытие отклонённых `"pr_opened"`-сессий на ветке `!isQualityGatePassed()` и в `requeueOrBlockUnverifiedTask` внедрено (`114/114 green`, `DennettAutonomyFalsificationTest` `6/6 green`), FQN `TaskStatus` убраны, `eneikproductionsys-backend-1` пересобран и `UP`. **Живое подтверждение в рантайме (трасса `3f8841ce`):** `0` `skipping duplicate`, `0` `Leaving pending_review`; после отказа quality gate в `08:16:30Z` задача успешно передиспатчена на `remotecli8` в `08:16:57Z` без повторного реплея.

---

## §36. P1 Work Order #34 (Механизм №36, `D013`/`D008` — Подавление 250-мс лог-спама и дублирования `STALL_DETECTED` для одного токена в `TocAnomalyDetector`, 2026-11-30 08:21 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1` за 7 мин после WO #33, `STALL_DETECTED = 258x`):**
  - `TocSentinelService:322` вызывает `TocAnomalyDetector.scanForStalls()` каждые 250 мс.
  - В `TocAnomalyDetector.java:132-162` при `dwellMs > dynamicLimitMs` метод на каждом 250-мс тике безусловно логирует `2x WARN` (`[TOC-SENTINEL][STALL_DETECTED]` и `[TOC-SENTINEL][STALL_ACTION]`) и добавляет дубликат в `detected` для одного и того же токена (`tok-20bfeb5f` в `AUTOMERGE_PROCESSING`, `+254ms` между строками, 516 строк лог-шума за 7 минут), засоряя `backend.log` на хосте с диском `/` = `70%`.
- **Философское основание (RAG):** `D013` (`RUNTIME_DRIFT` — устранение 250-мс телеметрического шторма без потери детекции узких мест), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `TocAnomalyDetector`, точечно без лишних абстракций и тегов `WO #34` в javadoc, НЕ трогать `JulesDispatchService` и `LOCKED_AUTONOMY`):**
  1. **Дедупликация уведомлений о stall per `(tokenId, nodeName)` (`TocAnomalyDetector.java:86-166`):**
     - Сохранить 100% инвариант TOC-графа: `node.setStallBottleneck(true)` выставляется на каждом скане, пока `dwellMs > dynamicLimitMs`, и `token.setStatus(STALLED)` срабатывает при `dwellMs > 2.5 * dynamicLimitMs`.
     - Отслеживать уже отрепорченные активные stall-состояния (например, `Set<String>` / `Map<String, Boolean>` по ключу `tokenId + ":" + activeNodeName`):
       - При первом обнаружении `dwellMs > dynamicLimitMs` для `(tokenId, activeNodeName)` — логировать `STALL_DETECTED`/`STALL_ACTION`, вызывать `recordAnomaly(report)` и добавлять в `detected`.
       - На последующих 250-мс сканах для того же `(tokenId, activeNodeName)`, пока не произошла эскалация в `STALLED` (`dwellMs > 2.5 * dynamicLimitMs`), **не** повторять `log.warn` и не плодить дубликаты `AnomalyReport`.
       - При эскалации `dwellMs > 2.5 * dynamicLimitMs` (перевод токена в `STALLED`) — залогировать и вернуть эскалированный `AnomalyReport` ровно 1 раз (далее токен не `ACTIVE` и пропускается).
     - В конце `scanForStalls()` очищать из трекера ключи токенов, которых больше нет среди `ACTIVE` (отсутствие утечки памяти).
  2. **Попперовские тесты-заслоны (`TocSentinelServiceTest` / новый точечный тест в `toc` + `DennettAutonomyFalsificationTest`, поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: повторный вызов `scanForStalls()` для одного и того же застрявшего токена (`dynamicLimitMs < dwellMs <= 2.5 * dynamicLimitMs`) возвращает отчёт только на первом скане, на втором возвращает пустой список, при этом `node.isStallBottleneck()` остаётся `true`.
     - Тест 2: при эскалации того же токена за `2.5 * dynamicLimitMs` `scanForStalls()` переводит токен в `STALLED`, возвращает эскалированный отчёт ровно 1 раз, а следующий скан снова возвращает пустой список.
     - Тест 3: прогон всех тестов `toc` (`TocSentinelServiceTest`, `AnomalyReportFalsificationTest`, `TocNodeTimeoutTest`) и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда и живая верификация:**
     - Выполнить `docker compose up -d --build backend` и `docker builder prune -f && docker image prune -f` (проверить диск `/` и зафиксировать `%`).
     - Подтвердить `:8080/actuator/health = UP` и резкое снижение `STALL_DETECTED` (отсутствие 250-мс дублей одного токена в живых логах `eneikproductionsys-backend-1`).
  4. **Фиксация:** семантический коммит `fix(d013): deduplicate repeated STALL_DETECTED reports per active token in TocAnomalyDetector` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Кандидаты в очередь после WO #34 (НЕ трогать в этом такте):**
  1. `DeepSeekWorktreeExecutionEngine`: обработка `DeepSeek output truncated (finish_reason=length)` (`2x` за 7 мин) и `No source changes to commit after excluding build artifacts` (`3x` за 7 мин).
- **Статус приёмки WO #34 (§36):** **ПРИНЯТО L1 (`6b994466`, `AESTHETIC_PASS` `4a61b362`, 2026-11-30 08:46 UTC)** — дедупликация `STALL_DETECTED` per `(tokenId, activeNodeName)` и очистка `reportedActiveStalls` внедрены (`50/50 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP`. **Живое подтверждение в рантайме:** всего `4` `STALL_DETECTED` за 7 мин против `258` до фикса (`-98.4%`); трасса `tok-e91e1a1c` подтверждает ровно 1 отчёт при первичном превышении (`44078 ms` в `08:37:56Z`) и ровно 1 при эскалации (`110290 ms` в `08:39:02Z`), `0` 250-мс дублей.

---

## §37. P1 Work Order #35 (Механизм №37, `D002`/`D013`/`D008` — Отзыв `pr_opened`-сессии по `pullNumber` при `branchName == null` в `BranchGarbageCollectorService`, 2026-11-30 08:46 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1` в установившемся режиме за 6 мин после WO #34 — ТОП-1 источник WARN: `18x` `Replaying stranded pr_opened workflow` + `5x` `[BRANCH-GC] No branch name available while retiring task`):**
  - В `AutoMergeService.java:1935-1940` при исчерпании 4-attempt automatic merge-conflict budget (Poka-yoke) вызывается `branchGarbageCollectorService.retireAbandonedBranchAndPR(task.getProject(), task, null, Integer.parseInt(pullNumber), ...)` с намеренно `branchName = null` (закрыть PR, но сохранить ветку), но с точным `pullNumber` (`#223`, `#227`, `#243`, `#245`).
  - В `BranchGarbageCollectorService.java:153` проверка `if (branchName == null || branchName.isBlank())` целиком пропускает Step 3.5 (session cleanup) даже при валидном `pullNumber > 0`, а в `sessionMatchesBranchOrPullNumber` (`:482-489`) ранний `if (session == null || branchName == null || branchName.isBlank()) return false;` стоит **до** проверки `session.getPrUrl().endsWith("/pull/" + pullNumber)`.
  - В результате после закрытия PR `#223` (`9d0cb525`), `#227` (`79aa6b68`), `#243` (`c54bdf07`), `#245` (`79392b6f`) их `JulesSessionEntity` остаются в статусе `"pr_opened"`, и `JulesDispatchService.reconcileStrandedPrOpenedWorkflows` каждые 60 с бесконечно реплеит уже закрытые PR.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет на сохранение активной `"pr_opened"`-сессии у закрытого PR при известном `pullNumber`), `D013` (`RUNTIME_DRIFT` — устранение минутного зомби-реплея закрытых PR), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `BranchGarbageCollectorService`, минимальный точечный фикс без лишних обёрток и тегов `WO #35` в javadoc, НЕ трогать `AutoMergeService`, `JulesDispatchService` и `LOCKED_AUTONOMY`):**
  1. **Сопоставление и отзыв сессии по `pullNumber` при `branchName == null` (`BranchGarbageCollectorService.java:153-170, 482-502`):**
     - В `retireAbandonedBranchAndPR` (`:153`): пропускать Step 3.5 с предупреждением только когда **отсутствуют оба идентификатора** (`(branchName == null || branchName.isBlank()) && (pullNumber == null || pullNumber <= 0)`). Когда `pullNumber != null && pullNumber > 0`, выполнять цикл Step 3.5 и отзывать строго ту активную сессию, которая совпадает через `sessionMatchesBranchOrPullNumber(session, branchName, pullNumber)` (не затрагивая параллельные сессии других PR той же задачи).
     - В `sessionMatchesBranchOrPullNumber(session, branchName, pullNumber)` (`:482-502`): сначала `if (session == null) return false;`, затем проверка `pullNumber != null && pullNumber > 0 && session.getPrUrl() != null && session.getPrUrl().endsWith("/pull/" + pullNumber)` → `return true;`, и только после этого `if (branchName == null || branchName.isBlank()) return false;` перед сопоставлением токенов по имени ветки.
  2. **Попперовские тесты-заслоны (`BranchGarbageCollectorServiceTest.java` + `DennettAutonomyFalsificationTest`, поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: `retireAbandonedBranchAndPR` с `branchName == null` и `pullNumber == 223` отзывает активную `"pr_opened"`-сессию с `prUrl = ".../pull/223"`, оставляя параллельную активную сессию той же задачи с `prUrl = ".../pull/224"` нетронутой.
     - Тест 2: `retireAbandonedBranchAndPR` с `branchName == null` и `pullNumber == null` по-прежнему пропускает отзыв сессий (не угадывает).
     - Тест 3: `BranchGarbageCollectorServiceTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  3. **Пересборка бэкенда, гигиена диска и живая верификация:**
     - Выполнить `docker compose up -d --build backend` и `docker builder prune -f && docker image prune -f` (удерживать диск `/` строго `< 70%`).
     - Подтвердить `:8080/actuator/health = UP` и отсутствие `[BRANCH-GC] No branch name available while retiring task` при `pullNumber != null` и затухание `Replaying stranded pr_opened workflow` для вновь закрываемых конфликтных PR.
  4. **Фиксация:** семантический коммит `fix(d002,d013): retire pr_opened session by pullNumber when branchName is null in BranchGarbageCollectorService` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Статус приёмки WO #35 (§37):** **ПРИНЯТО L1 (`1233f899`, `AESTHETIC_PASS` `3e43f91a`, 2026-11-30 09:07 UTC)** — отзыв `"pr_opened"`-сессии по `pullNumber` при `branchName == null` внедрён (`29/29 green`, `DennettAutonomyFalsificationTest` `6/6 green`), `eneikproductionsys-backend-1` пересобран и `UP`. **Живое подтверждение в рантайме:** `0` реальных `ERROR`, `0` `[BRANCH-GC] No branch name available while retiring task`, `BranchGarbageCollectorService` штатно закрывает стагнировавшие PR (`#301`, `#303`, `#305`) и отменяет их `"pr_opened"`-сессии.

---

## §38. P1 Work Order #36 (Механизм №38, `D002`/`D008`/`D013` — Ограниченное 1-шаговое read-only расширение контекста для существующих файлов при `SCOPE_INSUFFICIENT` в `DeepSeekWorktreeExecutionEngine`, 2026-11-30 09:08 UTC)
- **Эмпирический дефект (живые логи `eneikproductionsys-backend-1` за 7 мин после WO #35 — ТОП-1 причина отказов воркеров: `14x` `SCOPE_INSUFFICIENT` и `7x` `FALSIFIED after reflection` с `COMPILATION ERROR: cannot find symbol`):**
  - Когда `task.getFileScope()` пуст или не включает read-only зависимости (`EffectiveWeightCalculator.java`, `Tier.java`, `CodedEntityRegistry.java`, `pom.xml`), `worktreeManager.readScopedFiles(...)` передаёт модели только дерево файлов без их содержимого.
  - Модель корректно отвечает `SCOPE_INSUFFICIENT` с перечнем существующих файлов репозитория (иногда добавляя пояснения в скобках, например `"src/main/java/.../EffectiveWeightCalculator.java (readable in tree, but its exact public API...)"`).
  - В `DeepSeekWorktreeExecutionEngine.java:234-276, 682-708`:
    1. Для существующих файлов (`!allMissingNonExistent`) отсутствует read-only догрузка контекста — задача сразу срывается в `ClaimService` (`backoff=2m`) и зацикливается на `SCOPE_INSUFFICIENT`.
    2. `areAllMissingFilesAbsent` не очищает пояснения в скобках (`" (...)"`), из-за чего существующие файлы ошибочно классифицируются как `NON_EXISTENT_FILES` greenfield без чтения их содержимого, и модель галлюцинирует сигнатуры конструкторов/методов → `COMPILATION ERROR` → `FALSIFIED after reflection`.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет на ложную классификацию существующего файла как `NON_EXISTENT_FILES` и слепое повторение задачи с пустым контекстом), `D013` (`RUNTIME_DRIFT` — устранение холостого цикла `SCOPE_INSUFFICIENT` / `COMPILATION ERROR`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `DeepSeekWorktreeExecutionEngine`, минимально без новых сервисов/обёрток и без тегов `WO #36` в javadoc, НЕ ослаблять `FileScopeEnforcer`, `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` и `LOCKED_AUTONOMY`):**
  1. **Нормализация путей из `missingFiles` и разрешение существующих файлов (`DeepSeekWorktreeExecutionEngine.java`):**
     - Добавить компактный helper `extractRequestedRepoPath(String raw)`: обрезает пояснение после `" ("` (если есть), нормализует `\` → `/` и снимает ведущий `./`.
     - Использовать его в `areAllMissingFilesAbsent(...)` и при сопоставлении с `repoFiles` (строго точное совпадение с путями из `repoFiles`, отбрасывая `..`, ведущий `/`, `.git`, ограничение не более 12 файлов за шаг).
  2. **Ограниченный 1-шаговый read-only context expansion retry (`DeepSeekWorktreeExecutionEngine.java:234-276`):**
     - При `response.scopeStatus() == ScopeStatus.SCOPE_INSUFFICIENT` и `!poisonedCrossStack`: собрать список реально существующих в `repoFiles` запрошенных файлов (`existingMissingPaths`).
     - Если `!existingMissingPaths.isEmpty()` и `!contextExpansionUsed`:
       - Прочитать их содержимое через `worktreeManager.readScopedFiles(worktreePath, existingMissingPaths)` (**строго read-only** — НЕ добавлять в `declaredScope`, чтобы `FileScopeEnforcer` не расширял права записи!).
       - Дописать прочитанный блок в `scopedFilesContent` (если не пустой), выставить `contextExpansionUsed = true`, расширить `maxAttempts = Math.min(MAX_DRAFT_ATTEMPTS, maxAttempts + 1)`, передать лаконичный `reflectionFeedback` о том, что запрошенные существующие файлы добавлены read-only в контекст и требуется вернуть `scope_status="SUFFICIENT"`, обновить `session.setLastProgressAt(Instant.now())`, залогировать `INFO` и выполнить `continue;`.
     - Существующие ветки `POISONED_CROSS_STACK_SCOPE_INSUFFICIENT` (0 ретраев) и `greenfieldRetryUsed` (когда все отсутствуют) сохранить полностью нетронутыми.
  3. **Попперовские тесты-заслоны (`DeepSeekWorktreeExecutionEngineTest.java` + `DennettAutonomyFalsificationTest`, поведенческие имена без `Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: когда draft #1 возвращает `SCOPE_INSUFFICIENT` с существующими файлами из `repoFiles` (включая путь с пояснением в скобках `"src/main/java/.../Foo.java (declared scope is null...)"`), движок читает их через `readScopedFiles`, передаёт содержимое во 2-й попытке и доводит задачу до `SUFFICIENT` без изменения write-scope (`declaredScope`).
     - Тест 2: если draft #2 после read-only догрузки снова возвращает `SCOPE_INSUFFICIENT`, движок детерминированно завершает попытку после 1 ретрая (ровно 2 вызова LLM, без бесконечного цикла).
     - Тест 3: `DeepSeekWorktreeExecutionEngineTest` и `DennettAutonomyFalsificationTest` (`6/6 green`) — `100% green`.
  4. **Пересборка бэкенда, гигиена диска и живая верификация:**
     - Выполнить `docker compose up -d --build backend` и `docker builder prune -f && docker image prune -f` (удерживать диск `/` `< 70%`).
     - Подтвердить `:8080/actuator/health = UP`, появление read-only context expansion в логах для задач с `SCOPE_INSUFFICIENT` и отсутствие ложной классификации существующих файлов с `" (...)"` как `NON_EXISTENT_FILES`.
  5. **Фиксация:** семантический коммит `fix(d002,d013): expand read-only context once for existing missing files on SCOPE_INSUFFICIENT` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.

## §39. P0 Work Order #37 (Механизм №39, `D008`/`D013`/`D002` — `MainHealthCircuitBreaker`: красный `main` останавливает генерацию дублей и разрешает мёрж ремонтного PR, 2026-11-30 16:45 UTC)

- **Инцидент (живые данные `16:05–16:41 UTC`):** `main` продукта `eneikdru/eneik-factory-v2` красный с `08:52 UTC` (коммит `55e6043`, `CI=failure`, `MeasurementStorageMigrationTest`: «exactly one migration must use the reserved version V20261129223435304 ==> expected: <1> but was: <8>»). Из-за этого:
  - `AutoMergeService` не мёржит ни один PR (`ciStatus=failure` наследуется от базы), то есть **исходный ремонтный PR тоже смержить нельзя — станок заперт в самоблокировке**;
  - `OpsAuditorService.createTargetedRecoveryTask` каждые ~7–20 c создавал новую задачу `Recovery: Test Coverage` для `role=BARCAN-TAG-06` / `feature=d5609c8c-4483-4d97-a114-6f00185b0c7f` (петля: задача → PR → красный CI → poka-yoke retire → новая задача). Итог: `PK #341 → #1018`, `~680` пустых PR, очередь `queued` раздулась до `376`, `failed` = `731`;
  - простой продукта (`done` не растёт) — **7 ч 49 мин**, зафиксирован `scripts/idle_downtime_audit.py` (`/var/lib/eneik_downtime_ledger.json`, эпизод `dt-1796028741`).
- **Что уже сделано L1 как аварийный тормоз (не механизм, временно):** `ops_auditor_enabled=false` через `PUT /api/settings` (флуд прекращён: `0` новых `Recovery:`-задач за 60 c) и выведено из очереди `357` дублей `Recovery: Test Coverage` (`PATCH /internal/tasks/{id}` → `failed`: `queued 376 → 24`).
- **Философское основание (RAG):** `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS` — станок обязан различать «мой код сломан» и «база уже сломана»), `D013` (`RUNTIME_DRIFT` — холостой цикл вместо прогресса), `D002` (`INVALID_STATE` — нельзя считать неуспех, унаследованный от базы, доказательством вины PR).
- **Обязательные изменения L2 (строго 1 механизм — `MainHealthCircuitBreaker`, без новых сервисов-обёрток и без тегов `WO #37` в javadoc):**
  1. **Новый компактный сервис `MainHealthCircuitBreaker` (`src/main/java/com/eneik/production/services/quality/MainHealthCircuitBreaker.java`):**
     - `isMainBroken()` — читает статус последнего `workflow_run` ветки `main` через существующий GitHub-клиент станка, результат кэширует в памяти ≤ 120 c, при ошибке сети возвращает `false` (fail-open, чтобы не блокировать работу из-за сети).
     - `baseFailureSignatures()` — множество сигнатур падений базового коммита `main` (имя workflow + имя упавшего теста), чтобы отличить «унаследованный» красный от «своего».
     - `isInheritedFailure(prChecks)` — `true`, если все падения PR присутствуют в базовом `main` и PR не добавляет новых падений.
  2. **Стоп-кран генерации дублей (`OpsAuditorService.createTargetedRecoveryTask` + путь `executeDecision`):**
     - Если `breaker.isMainBroken()`: **не создавать** recovery-задачу, а писать `WARN` с указанием причины `main_ci_red` и возвращать `false`. Ровно одна (идемпотентно по заголовку `Recovery: main CI green`) ремонтная задача создаётся/переиспользуется вместо лавины.
     - Тот же заслон применить к автогенерации `ContinuousOrchestrationService`/`ProjectFlowService` для расширения объёма работ, пока `main` красный.
  3. **Разрешение мёржа ремонтного PR (`AutoMergeService`):**
     - Если `ciStatus=failure`, но `breaker.isInheritedFailure(...)` **и** PR помечен как ремонтный (`title` начинается с `fix(main-ci)`/метка `main-repair`), мёржить, логируя `MAIN_REPAIR_MERGE` с перечнем унаследованных падений. Никаких других послаблений `ciStatus` не вводить.
  4. **Попперовские тесты-заслоны (поведенческие имена, `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Тест 1: при `main` красном `createTargetedRecoveryTask` не создаёт задачу (ровно `0` вызовов `taskRepository.save`), а при зелёном — создаёт (поведение сохраняется).
     - Тест 2: `AutoMergeService` **не** мёржит PR с собственным падением, даже если база красная; и мёржит ремонтный PR, чьи падения целиком унаследованы от базы.
     - Тест 3: при недоступности GitHub API брейкер возвращает `isMainBroken()=false` (fail-open), генерация не блокируется.
  5. **Пересборка и живая верификация:** `docker compose up -d --build backend`, `docker builder prune -f && docker image prune -f` (диск `< 70%`), `:8080/actuator/health = UP`; в логах — `MAIN_HEALTH_BREAKER state=broken source=failure` и **ноль** новых `Recovery: Test Coverage` задач за 10 минут.
  6. **Восстановление штатного режима:** после деплоя включить `ops_auditor_enabled=true` (L1-аварийный тормоз снимается только вместе с брейкером) и убедиться, что аудитор работает, но не плодит дубли.
  7. **Фиксация:** семантический коммит `fix(d008,d013): brake recovery flood and allow repair merge while main CI is red` + отчёт `<= 20` строк в `docs/reports/PROGRAMMER_STATE.md`.

---

## §40. P0 Work Order #38 (Механизм №40, `D003`/`D005`/`D006`/`D008` — Закрытие обхода `eneik_budget_guard.py` по DeepSeek в Java `WorkerExecutionRouter` и `sovereign_host_bridge.py`, 2026-12-01 12:06 UTC)

- **Эмпирический дефект (диагностика L1 `2026-12-01`):**
  - Python-контур (`scripts/sovereign_host_bridge.py:286,171,180`) проверяет `eneik_budget_guard.can_use_deepseek()`, учитывает токены через `record_deepseek_usage()` и ставит cooldown через `mark_deepseek_exhausted()`.
  - Java `WorkerExecutionRouter.java` (`DEEPSEEK_WORKTREE` `:124-127`, `HYBRID` `:130-151`, `hasAvailableDeepSeekAccountOrKey()` `:221-232`) направляет задачи в `DeepSeekWorktreeExecutionEngine` → `DeepSeekApiClient` (`https://api.deepseek.com/chat/completions`) **в обход** `eneik_budget_guard.py`: нет pre-flight проверки лимита/баланса, нет учёта потраченных токенов в `budget_guard`, и при `402/429` не вызывается `mark_deepseek_exhausted()`.
  - Попутно в `scripts/eneik_budget_guard.py:239-241` переменная `cached_bal` читается до присваивания (оно происходит на строке `:248`), что при `usd_est + estimated_usd > daily_usd` вызывает `UnboundLocalError`.
- **Философское основание (RAG):** `D003` (`RIGID_API_REFERENT` — единый контракт учёта бюджета между Python-сторожем и Java-роутером), `D005` (`BUCHAK_REU_TAIL_RISK` — запрет неконтролируемого расхода DeepSeek), `D006` (`RAZ_DEONTIC_GATE`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — контракт `budget_guard` ↔ `WorkerExecutionRouter`, без тегов `WO #38` в javadoc, БЕЗ разморозки `eneik-factory-v2` / `backend` / `patrol`):**
  1. **Исправление `cached_bal` и HTTP-контракт на `scripts/sovereign_host_bridge.py:8095`:**
     - В `scripts/eneik_budget_guard.py:237-249`: читать `cached_bal = st.get("deepseek_last_balance_usd")` до проверки `usd_est + estimated_usd > daily_usd`.
     - В `scripts/sovereign_host_bridge.py`: добавить три компактных эндпоинта:
       - `GET /budget/deepseek/can-use` (query `estimated_usd`, default `0.03`) → `budget_guard.can_use_deepseek(...)` → `200 {"allowed": bool, "reason": str}`.
       - `POST /budget/deepseek/record` (JSON `{model, total_tokens, prompt_tokens, completion_tokens, prompt_cache_hit_tokens, source}`) → `budget_guard.record_deepseek_usage(...)` → `200 {"recorded_usd": float}`.
       - `POST /budget/deepseek/exhausted` (JSON `{reason}`) → `budget_guard.mark_deepseek_exhausted(reason)` → `200 {"marked": true}`.
  2. **Java-шлюз и заслон в `WorkerExecutionRouter.java` (и при необходимости компактный `DeepSeekBudgetGuardClient`):**
     - Использовать единый список URL `sovereign_host_bridge` (как в `LocalAgyCliClient.java:61-63`: `SOVEREIGN_HOST_BRIDGE_URL` / `http://host.docker.internal:8095` / `http://172.17.0.1:8095` / `http://127.0.0.1:8095`) с коротким таймаутом (например, 3 с).
     - Перед вызовом `deepSeekEngine.dispatch(...)` в `HYBRID` и `DEEPSEEK_WORKTREE` (и в `resolveEngine` / `hasAvailableDeepSeekAccountOrKey` или явном pre-flight методе): запрашивать `/budget/deepseek/can-use`:
       - При явном отказе (`allowed == false`): в `HYBRID` не вызывать `deepSeekEngine.dispatch(...)`, а переходить в `dispatchLocalAgyOnly(..., "DeepSeek budget_guard blocked: " + reason)`; в `DEEPSEEK_WORKTREE` возвращать `WorkerDispatchResult.failed("DEEPSEEK_BUDGET_GUARD_BLOCKED: " + reason, WorkerEngineType.DEEPSEEK_WORKTREE)`.
       - При сетевой недоступности моста (например, в unit-тестах без bridge-клиента или при временном рестарте моста) — поведение должно быть явно определено и протестировано (fail-open только при явном отсутствии/недоступности моста, но **строгий блок** при `allowed == false`).
     - При `DeepSeekQuotaExhaustedException` (HTTP `401/402/429`) вызывать `/budget/deepseek/exhausted` перед failover на `LOCAL_AGY`.
     - После успешного ответа `DeepSeekApiClient` / `DeepSeekWorktreeExecutionEngine` отправлять usage в `/budget/deepseek/record` (best-effort, не ломая успешный результат задачи).
  3. **Попперовские тесты-заслоны (поведенческие имена, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g` + Python unit test):**
     - Java: `WorkerExecutionRouterTest` — (a) при `budget_guard` `allowed=false` в `HYBRID` `deepSeekEngine.dispatch` вызывается `0` раз и происходит failover в `LOCAL_AGY`; (b) при `allowed=false` в `DEEPSEEK_WORKTREE` `deepSeekEngine.dispatch` вызывается `0` раз и возвращается `DEEPSEEK_BUDGET_GUARD_BLOCKED`; (c) при `DeepSeekQuotaExhaustedException` вызывается `markExhausted`; (d) `DennettAutonomyFalsificationTest` (`100% green`).
     - Python: `scripts/test_model_policy_and_budget.py` — (a) тест на `can_use_deepseek` при `usd_est > daily_usd` без `UnboundLocalError`; (b) тест на HTTP-обработчики `/budget/deepseek/can-use`, `/budget/deepseek/record`, `/budget/deepseek/exhausted` в `sovereign_host_bridge.py`.
  4. **Режим заморозки (`RELAY ONLY UNFROZEN`):**
     - **НЕ** снимать `/etc/eneik/FACTORY_FROZEN`, **НЕ** запускать `eneikproductionsys-backend-1`, `eneik-l1-patrol.timer`, `eneik-factory-watchdog.timer` и **НЕ** размораживать `eneik-factory-v2`. Верификация строго тестами (Docker Maven `-m 2g` и Python).
  5. **Фиксация:** семантический коммит `fix(d003,d005): enforce eneik_budget_guard DeepSeek limits in WorkerExecutionRouter and sovereign_host_bridge` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Следующий такт после WO #38 (НЕ трогать в этом такте):** `P0 WO #37` (`MainHealthCircuitBreaker`, §39).

---

## §41. P0 Work Order #39 (Механизм №41, `D003`/`D010`/`D008` — Единый токенный контракт `estimated_tokens` / `recorded_tokens` в Java `DeepSeekBudgetGuardClient` и `WorkerExecutionRouter`, 2026-12-01 18:38 UTC)

- **Основание:** Срочная директива Оператора `2026-12-01 18:35:00 UTC` (`OPERATOR_DIRECTIVES.md`): *«Всё считаем только в токенах теперь. Считаем только реальные затраты токенов.»* (Python-контур и мост `:8095` переведены в `7596086c`, `docs/reports/TOKEN_ACCOUNTING_2026-12-01.md`, `13/13` Python-тестов `OK`).
- **Эмпирический дефект (диагностика L1 `2026-12-01 18:38 UTC`):**
  - `DeepSeekBudgetGuardClient.java:63-64` (`canUseDeepSeek(double estimatedUsd)`) продолжает отправлять отменённый USD-параметр `GET /budget/deepseek/can-use?estimated_usd=0.0300`.
  - `WorkerExecutionRouter.java:194` хардкодит `budgetGuardClient.canUseDeepSeek(0.03)`, из-за чего `sovereign_host_bridge.py:226-228` вынужден конвертировать legacy `$0.03 / 0.27 * 1_000_000 = 111_111` токенов вместо фактического токенного резерва (`32_000` токенов в `sovereign_host_bridge.py:341`), искажая pre-flight гейт в `~3.5x` и сохраняя USD как учётную единицу в Java-контуре.
  - `WorkerExecutionRouterTest.java:356,392,419` проверяет устаревшую сигнатуру `canUseDeepSeek(0.03)` и отменённую причину `deepseek_daily_usd_limit(1.500/1.5)`.
- **Канонический контракт и ответственные механизмы:**
  1. `scripts/eneik_budget_guard.py` (внедрено в `7596086c`) — единый реестр и гейт **реальных токенов** (`deepseek_daily_tokens = 4_000_000`, `deepseek_turn_max_tokens = 400_000`, потолок Класса C `DEEPSEEK_DAILY_TOKENS_HARD_CAP = 40_000_000`). В USD оставлен исключительно физический стоп-кран баланса аккаунта (`deepseek_balance_floor_usd = 0.20`) и неактивное справочное зеркало `deepseek_usd_ref`.
  2. `scripts/sovereign_host_bridge.py` (`:8095`, внедрено в `7596086c`) — HTTP-шлюз: `GET /budget/deepseek/can-use?estimated_tokens=<N>` → `{"allowed": bool, "reason": str}`, `POST /budget/deepseek/record` → `{"recorded_tokens": int, "unit": "tokens"}`, `POST /budget/deepseek/exhausted` → `{"marked": true}`.
  3. `DeepSeekWorktreeExecutionEngine.java:526-547` (`recordTokenUsage`) — уже передаёт фактические `promptTokens`, `completionTokens`, `cachedTokens` в `budgetGuardClient.recordUsage(...)` (сохранить без изменений).
  4. **`DeepSeekBudgetGuardClient.java` + `WorkerExecutionRouter.java` (ответственный механизм для этого такта L2):** единственный оставшийся потребитель legacy `estimated_usd`; обязан перейти на чистый токенный контракт.
- **Философское основание (RAG):** `D003` (`RIGID_API_REFERENT` — единый токенный контракт между Java-роутером и Python-сторожем без USD-дрейфа), `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` — запрет на подмену реальных токенов оценочной долларовой абстракцией), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — Java-шлюз `DeepSeekBudgetGuardClient` + `WorkerExecutionRouter`, без тегов `WO #39` в javadoc, БЕЗ разморозки `eneik-factory-v2` / `backend` / `patrol`):**
  1. **Токенный pre-flight в `DeepSeekBudgetGuardClient.java`:**
     - Заменить `canUseDeepSeek(double estimatedUsd)` на `canUseDeepSeek(int estimatedTokens)` (добавить константу `public static final int DEFAULT_ESTIMATED_TOKENS = 32_000;`), формирующую ровно `GET /budget/deepseek/can-use?estimated_tokens=<N>` (`Math.max(0, estimatedTokens)`), без `estimated_usd`.
     - В `recordUsage(String model, int promptTokens, int completionTokens, int cachedTokens, String source)` сохранить передачу реальных `prompt_tokens`, `completion_tokens`, `prompt_cache_hit_tokens`, `total_tokens` (0 USD-полей).
  2. **Переключение вызова в `WorkerExecutionRouter.java`:**
     - В `checkDeepSeekBudgetGuard()` (`:190-195`) вызывать `budgetGuardClient.canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS)` (никаких USD-констант `0.03`).
  3. **Попперовские тесты-заслоны (поведенческие имена, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `DeepSeekBudgetGuardClientTest` (новый или расширенный): (a) `canUseDeepSeek(32_000)` шлёт `GET /budget/deepseek/can-use?estimated_tokens=32000` и **не** содержит `estimated_usd`; (b) `recordUsage(...)` шлёт фактические токены на `POST /budget/deepseek/record` и принимает `{"recorded_tokens": 10500, "unit": "tokens"}`; (c) при `allowed=false` и причине `deepseek_daily_tokens_limit(...)` возвращает `allowed=false`.
     - `WorkerExecutionRouterTest`: обновить проверки на `canUseDeepSeek(DeepSeekBudgetGuardClient.DEFAULT_ESTIMATED_TOKENS)` и токенную причину отказа (`deepseek_daily_tokens_limit(4000000/4000000)`) для `HYBRID` (failover в `LOCAL_AGY`, `0` вызовов `deepSeekEngine.dispatch`), `DEEPSEEK_WORKTREE` (`DEEPSEEK_BUDGET_GUARD_BLOCKED`) и `DeepSeekQuotaExhaustedException` → `markExhausted`.
     - `DennettAutonomyFalsificationTest`: `100% green`.
  4. **Режим заморозки (`RELAY ONLY UNFROZEN`):**
     - **НЕ** снимать `/etc/eneik/FACTORY_FROZEN`, **НЕ** запускать `eneikproductionsys-backend-1`, `patrol`, `watchdog` и **НЕ** размораживать `eneik-factory-v2`. Верификация строго тестами (Docker Maven `-m 2g`).
  5. **Фиксация:** семантический коммит `feat(d003,d010): switch DeepSeekBudgetGuardClient and WorkerExecutionRouter to token-only budget contract` (после снятия `root`-блока на `.git`, если он ещё активен) + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Следующий шаг после WO #39:** интеграция `fix/red-main-test-contract-wo13` в `main` (после снятия `root:root`-блока на `.git` и `/var/lib/eneik_budget.lock`).

---

## §42. P0 Work Order #40 (Механизм №42, `D010`/`D003`/`D008` — Честный `push`, проверка общей истории и пересинхронизация bare-mirror в `LocalAgyWorktreeExecutionEngine`, уточнено L1 2026-12-02 00:18 UTC)

- **Основание:** Поручение Оператора `2026-12-01` (*«Убери все призраки и баги!! Особенно всякие баги и артефакты, которые мешают приёмке работы воркеров!»*) и единый контракт приёмки PR с эталоном `DeepSeekWorktreeExecutionEngine.java:405-453`.
- **Эмпирический дефект (аудит L1 `2026-12-02 00:18 UTC`, `main = 2504496f`):**
  - В `LocalAgyWorktreeExecutionEngine.java:286-298` перед `push` отсутствует `worktreeManager.verifyCommonHistoryWithBase(worktreePath, startingBranch)` (риск пуша orphan-коммита и `422 no history in common with main`).
  - В `LocalAgyWorktreeExecutionEngine.java:289-293` сбой `worktreeManager.push(worktreePath, workerBranch)` перехватывается и проглатывается (`log.warn(...)`), после чего движок всё равно вызывает `openPullRequest(task, workerBranch, startingBranch)`.
  - При провале `openPullRequest` (`:295-298`, пустой/null URL) бросается `RuntimeException` в общий `catch` (`:318-325`): статус пишется как `"closed_no_code"` вместо `"pr_creation_failed"`, `prUrl` не обнуляется явно, и `worktreeManager.resyncMirrorWithOriginMain(task.getProject())` не вызывается.
- **Ответственный механизм и канонический контракт:**
  - `src/main/java/com/eneik/production/services/worker/agy/LocalAgyWorktreeExecutionEngine.java` (выравнивание с `DeepSeekWorktreeExecutionEngine.java:405-453`):
    - **Orphan / push failure:** при сбое `verifyCommonHistoryWithBase` или `worktreeManager.push` — `resyncMirrorWithOriginMain(task.getProject())` (если проект задан), `prUrl = null`, `status = "push_failed"` (для сбоя push) / `"pr_creation_failed"` (для orphan-истории), `belnapStatus = FALSE`, `closedAt = now`, `updatedAt = now`, возврат `WorkerDispatchResult.failed(sessionId, err, WorkerEngineType.LOCAL_AGY)`; `openPullRequest(...)` **не вызывается**.
    - **PR creation failure:** при `pullRequestUrl == null || pullRequestUrl.isBlank()` — `resyncMirrorWithOriginMain(task.getProject())` (если проект задан), `prUrl = null`, `status = "pr_creation_failed"`, `belnapStatus = FALSE`, `closedAt = now`, `updatedAt = now`, возврат `WorkerDispatchResult.failed(sessionId, err, WorkerEngineType.LOCAL_AGY)`.
    - **`poll(UUID sessionId)` (`:347`):** явно распознавать `"push_failed"` и `"pr_creation_failed"` как терминальный отказ наряду с `belnap.isFalsified()` / `"closed_no_code"` / `"failed"`.
- **Философское основание (RAG):** `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` — запрет на сокрытие физического сбоя git-push), `D003` (`RIGID_API_REFERENT` — единый контракт приёмки PR между `LOCAL_AGY` и `DEEPSEEK_WORKTREE`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `LocalAgyWorktreeExecutionEngine.java`, БЕЗ снятия `/etc/eneik/FACTORY_FROZEN` и без запуска `backend`/`patrol`/`watchdog`):**
  1. Перед `worktreeManager.push` вызывать `worktreeManager.verifyCommonHistoryWithBase(worktreePath, startingBranch)`; при исключении — `resyncMirrorWithOriginMain`, `prUrl = null`, `status = "pr_creation_failed"`, `BelnapStatus.FALSE`, возврат `WorkerDispatchResult.failed(...)` (без вызова `push` и `openPullRequest`).
  2. Убрать проглатывание ошибки `worktreeManager.push(worktreePath, workerBranch)` (`:289-293`): при исключении — `resyncMirrorWithOriginMain`, `prUrl = null`, `status = "push_failed"`, `BelnapStatus.FALSE`, `closedAt`/`updatedAt`, возврат `WorkerDispatchResult.failed(...)` (без вызова `openPullRequest`).
  3. При пустом/null URL от `openPullRequest(...)` — `resyncMirrorWithOriginMain`, `prUrl = null`, `status = "pr_creation_failed"`, `BelnapStatus.FALSE`, `closedAt`/`updatedAt`, возврат `WorkerDispatchResult.failed(...)`.
  4. В `poll()` (`:347`) добавить явную проверку `"push_failed"` и `"pr_creation_failed"`.
  5. **Попперовские тесты-заслоны (`LocalAgyWorktreeExecutionEngineTest` + `DennettAutonomyFalsificationTest`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - (a) при исключении в `worktreeManager.push` `githubPrService.createPullRequest` вызывается `0` раз, вызывается `resyncMirrorWithOriginMain`, статус `push_failed`, `prUrl == null`;
     - (b) при пустом `Optional.empty()` от `githubPrService.createPullRequest` вызывается `resyncMirrorWithOriginMain`, статус `pr_creation_failed`, `prUrl == null`;
     - (c) при исключении в `verifyCommonHistoryWithBase` `push` и `createPullRequest` не вызываются, вызывается `resyncMirrorWithOriginMain`, статус `pr_creation_failed`;
     - (d) `DennettAutonomyFalsificationTest` — `100% green`.
  6. **Фиксация:** семантический коммит `fix(d010,d003): fail honestly on push and PR errors with mirror resync in LocalAgyWorktreeExecutionEngine` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Следующая очередь по приёмке воркеров (по 1 механизму за такт, НЕ трогать в WO #40):**
  - **WO #41:** см. §43 ниже.
  - **WO #42:** отвязка `handlePrOpenedWorkflow` и приёмки суверенных PR (`LOCAL_AGY`, `DEEPSEEK_WORKTREE`) от legacy `JulesDispatchService` / `JulesApiClient`.

---

## §43. P0 Work Order #41 (Механизм №43, `D002`/`D010`/`D013`/`D008` — Устранение гонки и дублирования `preSaved` / `superseded` в `JulesDispatchService`, 2026-12-02 00:27 UTC)

- **Основание:** Поручение Оператора `2026-12-01` (*«Убери все призраки и баги!! Особенно всякие баги и артефакты, которые мешают приёмке работы воркеров!»*) и форензика L1 по `JulesDispatchService.java:744-828`.
- **Эмпирический дефект (аудит L1 `2026-12-02 00:27 UTC`, `main = 56f9d8c4`):**
  - В `JulesDispatchService.java:746-781` перед асинхронным запуском создаётся синтетическая строка `preSaved` (`externalSessionId = "local-agy-" + worktreeToken`, даже для `DEEPSEEK_WORKTREE`/`HYBRID`), а внутри `sovereignWorkerExecutor.submit(...)` вызов `workerExecutionRouter.dispatch(task, account, mode)` создаёт **вторую** строку `JulesSessionEntity` (`engineSessionId`).
  - Во время работы воркера в БД одновременно существуют 2 `running`-сессии на одну задачу; `engineSessionId` попадает в `activeSovereignSessionIds` только **после** завершения `dispatch(...)` (`:768`), после чего `preSaved` получает статус `"superseded"`, засоряя `jules_sessions`, WIP-счётчики и приёмку.
  - При `RejectedExecutionException` (или сбое `sovereignWorkerExecutor.submit(...)`) `preSavedId` и `activeTaskId` не удаляются из `activeSovereignSessionIds`/`activeSovereignTaskIds`, а `preSaved` зависает в `"running"`.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет на двойное состояние одной задачи), `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` — единая линия происхождения сессии без `superseded`-призраков), `D013` (`RUNTIME_DRIFT`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — единый жизненный цикл суверенной сессии, БЕЗ снятия `/etc/eneik/FACTORY_FROZEN` и без запуска `backend`/`patrol`/`watchdog`):**
  1. **Переиспользование канонической сессии (`existingSessionId`):**
     - В `WorkerExecutionEngine` добавить default-перегрузку `WorkerDispatchResult dispatch(TaskEntity task, AccountEntity account, String mode, UUID existingSessionId)` (по умолчанию делегирует в `dispatch(task, account, mode)`).
     - В `WorkerExecutionRouter`, `LocalAgyWorktreeExecutionEngine` и `DeepSeekWorktreeExecutionEngine` поддержать `existingSessionId`: если передан и найден в `sessionRepository`, обновлять существующую `JulesSessionEntity` in-place (`workerEngine`, `externalSessionId`, `status`, `updatedAt`, `lastProgressAt`), не создавая дубль. В режиме `HYBRID` при failover `DeepSeek → LOCAL_AGY` передавать тот же `existingSessionId` (ровно **1** строка в `jules_sessions`, `0` `"superseded"`).
  2. **Атомарная регистрация и защита `submit` в `JulesDispatchService.java:744-828`:**
     - Передавать `preSavedId` в `workerExecutionRouter.dispatch(task, account, mode, preSavedId)`.
     - Обернуть `sovereignWorkerExecutor.submit(...)` в `try/catch (RuntimeException ex)`: при сбое постановки в пул немедленно очищать `activeSovereignSessionIds`/`activeSovereignTaskIds`, переводить `preSaved` в `"failed"` (`closedAt`/`updatedAt`/`closureReason`) и вызывать `claimService.releaseClaimToQueue(task.getId(), err)`.
     - Сохранить защитное закрытие `superseded` только как fallback, если внешний/mock-движок вернул отличный `sessionId`.
  3. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - (a) Асинхронный dispatch через `LocalAgyWorktreeExecutionEngine` / `DeepSeekWorktreeExecutionEngine` переиспользует `preSavedId` (`1` сессия, `0` `"superseded"`, при `pr_opened` вызывается `handlePrOpenedWorkflow`).
     - (b) В `HYBRID` при failover `DeepSeek → LOCAL_AGY` с `existingSessionId` сохраняется тот же `sessionId` (`0` дублей).
     - (c) При `RejectedExecutionException` от `sovereignWorkerExecutor` `preSaved` переходит в `"failed"`, вызывается `releaseClaimToQueue`, а `activeSovereignSessionIds`/`activeSovereignTaskIds` очищаются.
     - (d) `DennettAutonomyFalsificationTest` — `100% green`.
  4. **Фиксация:** семантический коммит `fix(d002,d010): unify sovereign session lifecycle and eliminate preSaved/superseded race in JulesDispatchService` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Следующий такт (НЕ трогать в WO #41):** **WO #42** — вынос `handlePrOpenedWorkflow` и приёмки суверенных PR из legacy `JulesDispatchService` (см. §44 ниже).

---

## §44. P0 Work Order #42 (Механизм №44, `D010`/`D003`/`D002`/`D008` — Выделение `SovereignPrAcceptanceService` и ликвидация `/pull/mock-` симулякра при приёмке суверенных PR, 2026-12-02 00:48 UTC)

- **Основание:** Поручение Оператора `2026-12-01` (*«Убери все призраки и баги!! Особенно всякие баги и артефакты, которые мешают приёмке работы воркеров!»*) и аудит L1 `JulesDispatchService.java:2399-2538`.
- **Эмпирический дефект (аудит L1 `2026-12-02 00:48 UTC`, `main = 0b5aba9a`):**
  - В `JulesDispatchService.java:2503-2507` при пустом/`null` `session.getPrUrl()` система фабрикует симулякр `https://github.com/<repo>/pull/mock-<taskId>` и проталкивает задачу в `pending_review` / `executeCodeReview` вместо честного отказа.
  - Координация приёмки суверенных PR (`LOCAL_AGY`, `DEEPSEEK_WORKTREE`, `HYBRID`: атомарный 5-минутный lease `claimPrOpenedWorkflow`/`releasePrOpenedWorkflowClaim`, проверка `isQualityGatePassed()`, перевод в `pending_review` / `chaotic`-ревью) жёстко вшита в 6600-строчный legacy-монолит `JulesDispatchService`, завязанный на `JulesApiClient`.
  - Замечание Эстетика (`0b5aba9a`): в `JulesDispatchService.dispatchInternal` очистка `activeSovereign*` продублирована в `finally` и `catch (RuntimeException)`.
- **Философское основание (RAG):** `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` — категорический запрет на `/pull/mock-` симулякры), `D003` (`RIGID_API_REFERENT` — отвязка приёмки суверенных PR от `JulesApiClient`), `D002` (`INVALID_STATE`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `SovereignPrAcceptanceService` + делегирование из `JulesDispatchService`, БЕЗ снятия `/etc/eneik/FACTORY_FROZEN` и без запуска `backend`/`patrol`/`watchdog`):**
  1. **Новый сервис `src/main/java/com/eneik/production/services/worker/SovereignPrAcceptanceService.java` (0 зависимостей на `JulesApiClient`):**
     - Идемпотентный 5-минутный lease (`claimPrOpenedWorkflow` / `releasePrOpenedWorkflowClaim` через `JulesSessionRepository`) с освобождением при `RuntimeException` и при сохранении `task=claimed && session=pr_opened`.
     - **Ликвидация `/pull/mock-<taskId>` (`D010`):** если `session.getPrUrl()` `null`/blank — категорически запрещено синтезировать `/pull/mock-`; переводить сессию в `"pr_creation_failed"` (`closedAt`/`updatedAt`/`closureReason`), вызывать `claimService.releaseClaimToQueue(task.getId(), reason)` и **не** переводить задачу в `pending_review` / `executeCodeReview`.
     - При валидном `prUrl` и `task.isQualityGatePassed()`: `systemProgressTracker.recordProgress()`, `claimService.complete(task.getId())` (если claim активен), перевод в `TaskStatus.pending_review` (или немедленный вызов переданного колбэка для `cynefinDomain == "chaotic"`). При `!task.isQualityGatePassed()`: сессия → `"failed"`, вызов `requeueOrBlockUnverifiedTask`.
  2. **Интеграция в `JulesDispatchService.java` (обратная совместимость для `AutoMergeService` и `JulesDispatchServiceTest`):**
     - Делегировать lease и implementer-приёмку `handlePrOpenedWorkflow(...)` в `SovereignPrAcceptanceService` (убрав ветку `/pull/mock-` полностью).
     - Свести дублирующуюся очистку `activeSovereign*` в `dispatchInternal` (`finally` и `catch`) в единый приватный helper `clearActiveSovereignTracking(...)` (замечание Эстетика `0b5aba9a`).
  3. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `SovereignPrAcceptanceServiceTest`: (a) валидный `prUrl` + `qualityGatePassed=true` переводит задачу в `pending_review` без дублирования; (b) `prUrl == null`/blank **не** генерирует `/pull/mock-`, переводит сессию в `"pr_creation_failed"`, освобождает claim в очередь и не переводит задачу в `pending_review`; (c) конкурентный вызов при `claimPrOpenedWorkflow == 0` является no-op; (d) `RuntimeException` освобождает lease (`releasePrOpenedWorkflowClaim`).
     - Проверить `SovereignSessionLifecycleFalsificationTest`, затронутые тесты `JulesDispatchServiceTest` и `DennettAutonomyFalsificationTest` (`100% green`).
  4. **Фиксация:** семантический коммит `feat(d010,d003): extract SovereignPrAcceptanceService and eliminate mock PR URL simulacrum` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **После закрытия WO #42 (в следующем такте L1):** проверить чистоту контура и запланировать вычитание legacy-ветки `superseded` / эвристики `findByTaskId` (замечание Эстетика `0b5aba9a`).

---

## §45. P0 Work Order #43 (Механизм №45, `D002`/`D010`/`D003`/`D008` — Subtraction-First: `SovereignSessionResolver`, вычитание эвристики `findByTaskId` и legacy-ветки `superseded`, 2026-12-02 01:05 UTC)

- **Основание:** Поручение Оператора `2026-12-01` (*«Убери все призраки и баги!!»*) и аудит Эстетика (`0b5aba9a`, `5434f816`) после принятия WO #41 (`6603df71`) и WO #42 (`d24a44c3`).
- **Эмпирический дефект (аудит L1 `2026-12-02 01:05 UTC`, `main = 5434f816`):**
  - В `LocalAgyWorktreeExecutionEngine.java:115-160,572` и `DeepSeekWorktreeExecutionEngine.java:136-180,899` продублированы логика инициализации/сброса `JulesSessionEntity`, метод `extractWorktreeToken(...)` и хрупкая эвристика `sessionRepository.findByTaskId(taskId)` (`worktreePath == null`) при `existingSessionId == null`.
  - В `JulesDispatchService.java:811-819` сохраняется legacy-ветка `finished.setStatus("superseded")`, а в строках `545, 575, 579, 581` оставлены 4 FQN-ссылки `com.eneik.production.services.worker.SovereignPrAcceptanceService`.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет на неявный эвристический захват чужой сессии по `findByTaskId` и создание `superseded`-призраков), `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK`), `D003` (`RIGID_API_REFERENT`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — единая резолюция суверенной сессии + вычитание legacy-шума, БЕЗ снятия `/etc/eneik/FACTORY_FROZEN` и без запуска `backend`/`patrol`/`watchdog`):**
  1. **Единый helper `src/main/java/com/eneik/production/services/worker/SovereignSessionResolver.java` (0 зависимостей на `JulesApiClient`):**
     - `extractWorktreeToken(String externalSessionId)` (извлечение UUID-суффикса для `local-agy-` / `deepseek-wt-`, иначе новый UUID).
     - `resolveOrCreateSession(...)`: при `existingSessionId != null` загружает сессию по `findById(existingSessionId)` и сбрасывает поля in-place (`workerEngine`, `externalSessionId`, `status`, `closedAt = null`, `updatedAt`, `lastProgressAt`); при `existingSessionId == null` (или ненайденном ID) создаёт новую чистую `JulesSessionEntity` **без** вызова `sessionRepository.findByTaskId(...)`.
  2. **Делегирование и вычитание в `LocalAgyWorktreeExecutionEngine.java` и `DeepSeekWorktreeExecutionEngine.java`:**
     - Заменить дублированные блоки резолюции сессии и `extractWorktreeToken` на вызов `SovereignSessionResolver`; полностью удалить эвристику `sessionRepository.findByTaskId(taskId)`.
  3. **Вычитание `superseded` и FQN-шума в `JulesDispatchService.java`:**
     - Удалить legacy-ветку `finished.setStatus("superseded")` (`:811-819`): `preSavedId` является единственной канонической сессией (если `asyncResult.sessionId()` неожиданно отличается от `preSavedId` — только диагностический `log.error`, без создания `"superseded"`-статуса; при необходимости выровнять моки в `JulesDispatchServiceTest`, чтобы они возвращали переданный `existingSessionId`).
     - Заменить 4 FQN-ссылки `com.eneik.production.services.worker.SovereignPrAcceptanceService` (`:545, :575, :579, :581`) на обычный `import`.
  4. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - `SovereignSessionResolverTest`: (a) `existingSessionId != null` переиспользует и сбрасывает сессию in-place с сохранением `worktreeToken`; (b) `existingSessionId == null` создаёт новую сессию и `verify(sessionRepository, never()).findByTaskId(any())`; (c) `extractWorktreeToken` парсит валидный токен и безопасно генерирует UUID на невалидный.
     - Зелёный прогон `SovereignSessionLifecycleFalsificationTest`, `LocalAgyWorktreeExecutionEngineTest`, `SovereignPrAcceptanceServiceTest`, `JulesDispatchServiceTest` и `DennettAutonomyFalsificationTest` (`100% green`).
  5. **Фиксация:** семантический коммит `refactor(d002,d010): unify SovereignSessionResolver and remove findByTaskId heuristic and superseded legacy branch` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **После закрытия WO #43 (в следующем такте L1):** проверить оставшиеся `/pull/mock-` в `JulesDispatchService.java:4486,4751` (review-dispatch ветка) и решить, закрывать ли их отдельным тактом WO #44 или переводить контур в `AUDIT_READY`.

---

## §46. P0 Work Order #44 (Механизм №46, `D010`/`D002`/`D008` — Полная ликвидация последних `/pull/mock-` симулякров в ветках ревью `JulesDispatchService`, 2026-12-02 01:24 UTC)

- **Основание:** Поручение Оператора `2026-12-01` (*«Убери все призраки и баги!! Особенно всякие баги и артефакты, которые мешают приёмке работы воркеров!»*) и аудит L1 + Эстетика (`7fdef9c3`) после принятия WO #43 (`7b3c265d`).
- **Эмпирический дефект (аудит L1 `2026-12-02 01:24 UTC`, `main = 7fdef9c3`):**
  - Во всей кодовой базе `src/main/java/` остались ровно 2 симулякра `/pull/mock-` — оба в `src/main/java/com/eneik/production/services/jules/JulesDispatchService.java`:
    1. `applySovereignReviewVerdict` (`:4477-4480`): при `null`/blank `effectivePrUrl` фабрикует `https://github.com/<repo>/pull/mock-<originalTaskId>` и далее передаёт его в `prReviewPipelineService.onPrOpened(effectivePrUrl, ...)` (`:4527`), переводя задачу в `TaskStatus.review`.
    2. `completeReviewerFallback` (`:4742-4745`): при `null`/blank `implementerSession.getPrUrl()` фабрикует `https://github.com/<repo>/pull/mock-<originalTaskId>` и далее передаёт его в `prReviewPipelineService.onPrOpened(prUrl, ...)` (`:4799`), переводя задачу в `TaskStatus.review`.
- **Философское основание (RAG):** `D010` (`ELVIN_GOLDMAN_16_LEVEL_OF_ABSTRACTION_LOCK` — ноль симулякров PR в приёмке), `D002` (`INVALID_STATE` — запрет на перевод задачи без реального PR в `TaskStatus.review`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — fail-closed приёмка ревью без `/pull/mock-`, БЕЗ снятия `/etc/eneik/FACTORY_FROZEN` и без запуска `backend`/`patrol`/`watchdog`; `SovereignSessionResolver` не усложнять):**
  1. **Удаление `/pull/mock-` в `applySovereignReviewVerdict` (`:4477-4480`) и `completeReviewerFallback` (`:4742-4745`):**
     - Если реальный `prUrl` отсутствует (`null` или blank) — **категорически запрещено** синтезировать `/pull/mock-<taskId>`, вызывать `prReviewPipelineService.onPrOpened(...)` или переводить `originalTask` в `TaskStatus.review`.
     - Вместо этого (через общий компактный приватный helper `failMissingPrUrlInReview(...)` в `JulesDispatchService`, без дублирования):
       - Переводить `implementerSession` в `"pr_creation_failed"` (`closedAt = Instant.now()`, `updatedAt = Instant.now()`, `closureReason` с указанием отсутствия реального `prUrl`).
       - Если `!originalTask.isTerminal()`, переводить `originalTask` в `TaskStatus.blocked`, записывать честный `julesDispatchStatus`, вызывать `projectFlowService.clearReviewFallbackNullVerdictRetries(originalTask)` и сохранять обе сущности.
       - Логировать `log.error(...)` и немедленно возвращаться (`return`).
  2. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Добавить тесты в `JulesDispatchServiceTest` (или `SovereignSessionLifecycleFalsificationTest`):
       - (a) `applySovereignReviewVerdict` с `prUrl == null`/blank и `implementerSession.prUrl == null`/blank: `never()` вызывает `prReviewPipelineService.onPrOpened(...)`, переводит `implementerSession` в `"pr_creation_failed"`, `originalTask` в `TaskStatus.blocked` (не `review`).
       - (b) `completeReviewerFallback` с `implementerSession.prUrl == null`/blank: `never()` вызывает `prReviewPipelineService.onPrOpened(...)`, переводит `implementerSession` в `"pr_creation_failed"`, `originalTask` в `TaskStatus.blocked` (не `review`).
     - Подтвердить `0` вхождений `/pull/mock-` в коде `src/main/java/` (кроме javadoc-пояснений о запрете) и `100% green` `JulesDispatchServiceTest`, `SovereignPrAcceptanceServiceTest`, `SovereignSessionLifecycleFalsificationTest`, `DennettAutonomyFalsificationTest`.
  3. **Фиксация:** семантический коммит `fix(d010,d002): eliminate remaining /pull/mock- simulacra in review verdict handlers` + краткий отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **После закрытия WO #44 (в следующем такте L1):** финальный аудит L1 и перевод контура в `STATUS: AUDIT_READY — ВСЕ АКТИВНЫЕ НАРЯДЫ ЗАКРЫТЫ` (при `0` `/pull/mock-` и `100% green` заслонов).

---

## §47. P0 Work Order #45 (`D003`/`D008` — Синхронизация 4-аргументного контракта `dispatch(..., UUID)` в тестах и пересборка `backend` перед разморозкой, 2026-12-02 15:09 UTC)

- **Основание:** Поручение Оператора (*«Делай то что необходимо»*) и полный прогон `mvn test -B` (`2668` тестов, `2666/2668`), выявивший 2 стабильных падения при переходе `WorkerExecutionRouter` / `LocalAgyWorktreeExecutionEngine` на 4-аргументный `dispatch(TaskEntity, AccountEntity, String, UUID)`.
- **Эмпирический дефект (подтверждено изолированным прогоном в Docker Maven, `2026-12-02 15:08 UTC`):**
  1. `src/test/java/com/eneik/production/services/jules/JulesDispatchServiceFalsificationTest.java:307-308` (`gate19_1_activeFallbackLocalAgySessionIsNotFalselyKilledByPollStatus`) переопределяет 3-аргументный `dispatch(TaskEntity, AccountEntity, String)`, тогда как `JulesDispatchService` вызывает 4-аргументный `dispatch(TaskEntity, AccountEntity, String, UUID)`.
  2. `src/test/java/com/eneik/production/services/OrchestrationStatusTest.java:34-37` (`testFullTaskLifecycleWithReview`) ставит Mockito-заглушку на 3-аргументный `localAgyWorktreeExecutionEngine.dispatch(any(), any(), any())`, из-за чего 4-аргументный вызов из `WorkerExecutionRouter` возвращает `null` и тест падает по `ConditionTimeoutException` (`line 136`).
- **Обязательные шаги L2 (строго сохраняя `/etc/eneik/FACTORY_FROZEN`, без запуска `patrol`/`watchdog` и без активации `eneik-factory-v2`):**
  1. **Синхронизация 4-аргументного контракта в обоих тестах:** обновить `@Override` в `JulesDispatchServiceFalsificationTest` и Mockito-стаб в `OrchestrationStatusTest` под 4-аргументный `dispatch(..., UUID)` (сохранив 3-аргументную совместимость только если она реально вызывается, без ослабления ассертов).
  2. **Полный прогон `mvn test -B` (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):** подтвердить `0` failures, `0` errors, `0` skipped по всему сьюту (`2668/2668 GREEN`). Зафиксировать коммит `fix(d003): align 4-arg dispatch contract in falsification and lifecycle tests`.
  3. **Пересборка и префлайт `backend` (`remotecli` владеет `.env`):** выполнить `docker compose up -d --build backend`, проверить `GET http://127.0.0.1:8080/actuator/health -> UP` и убедиться, что `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) остаётся в `status=frozen` без ошибок запуска и с сохранённым `repository_url`.
  4. **Отчёт:** краткая запись (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.






---

## §48. P0 Work Order #46 (`D002`/`D008`/`D013` — Устранение мёртвого цикла `MAIN_CI_RECOVERY` и слияния в `decompositionRefused` вишлисты в `ProjectFlowService` / `ContinuousOrchestrationService`, 2026-12-02 16:07 UTC)

- **Основание (патруль L1 `wake_l1_diagnose`, `eneik-factory-v2` `a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
  - Продукт `eneik-factory-v2` застрял в `BLOCKED_BY_MAIN_CI` (`done=60, queued=0, claimed=0, in_progress=0, failed=1149`) из-за падений `TelemetryMetricsServiceTest` и `InternalServiceTest` на `main`.
  - В живых логах `eneikproductionsys-backend-1` (`16:01–16:05 UTC`) каждые ~80с повторяется тупиковый цикл:
    1. `ContinuousOrchestrationService` (`:1174`) создаёт новый `MAIN_CI_RECOVERY` wishlist (`source=self_falsification`, `tocConstraintRef="MAIN_CI_RECOVERY"`), т.к. `hasActiveWishlist` (`:1133-1137`) возвращает `false`.
    2. `ProjectFlowService.groupSimilarWishlistItems` (`:7579-7670`) берёт ВСЕ `WishlistStatus.pending` вишлисты, **не исключая** `decompositionRefused()` (которые умышленно остаются в `pending` и молча отбрасываются `withholdFromCompileDispatch` `:2500-2528`), сливает новый `MAIN_CI_RECOVERY` wishlist в мёртвый `e72db828-7c5b-417d-bc2b-0e5303cd2ba5` и переводит новый вишлист в `dismissed`.
    3. `executeOrchestrate` пропускает `e72db828` (т.к. `decompositionRefused() == true`), 0 задач создаётся, а `ContinuousOrchestrationService` (`:1181`) безусловно вызывает `projectFlowService.dispatchQueuedTasks(project.getId())`, что каждые ~80с бросает `ERROR`: `Operational action DISPATCH_QUEUED_TASKS is not blocked by Flow Core state BLOCKED_BY_MAIN_CI; its own precondition is unmet - there is nothing for it to act on right now.`
- **Философское основание (RAG):** `D002` (`INVALID_STATE` — запрет слияния живого `pending` вишлиста в `decompositionRefused` или потери инварианта `MAIN_CI_RECOVERY`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`), `D013` (`RUNTIME_DRIFT`).
- **Обязательные изменения L2 (строго 1 механизм — защита `groupSimilarWishlistItems` и вызова `dispatchQueuedTasks` при `MAIN_CI_RECOVERY`):**
  1. **В `ProjectFlowService.groupSimilarWishlistItems` (`:7579-7670`):**
     - Исключить из кластеризации/слияния вишлисты с `w.decompositionRefused()` (они являются поглощающим `withhold`-состоянием и не могут принимать новые `pending` вишлисты в качестве `survivor` или сливаться).
     - Исключить из слияния с не-`MAIN_CI_RECOVERY` вишлисты с `tocConstraintRef == "MAIN_CI_RECOVERY"` (или `source == WishlistSource.self_falsification`), чтобы `MAIN_CI_RECOVERY` никогда не терял свой тег/источник и не помечался `dismissed` чужим вишлистом.
  2. **В `ContinuousOrchestrationService` (`:1178-1186`):**
     - Вызывать `projectFlowService.dispatchQueuedTasks(project.getId())` после `orchestrate(...)` только если в проекте реально есть задачи в статусе `TaskStatus.queued` (например, `taskRepository.countByProjectIdAndStatus(project.getId(), TaskStatus.queued) > 0` или аналогичный существующий счётчик), не спамя `ERROR` при асинхронной компиляции или пустой очереди.
  3. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Добавить воспроизводящие тесты (в `ProjectFlowService` / `ContinuousOrchestrationService` test suite):
       - (a) `Gate`: новый `MAIN_CI_RECOVERY` wishlist (`pending`) НЕ сливается в существующий `decompositionRefused()` `pending` wishlist и НЕ переводится в `dismissed`.
       - (b) `Gate`: при `orchestrate` с 0 `queued` задач `ContinuousOrchestrationService` не вызывает `dispatchQueuedTasks` с пустой очередью и не роняет цикл исключением.
     - Прогнать релевантные тесты + `DennettAutonomyFalsificationTest` (`100% GREEN`).
  4. **Пересборка `backend` и фиксация:** `docker compose up -d --build backend`, проверка `/actuator/health -> UP` и логов `eneikproductionsys-backend-1` (нет цикла `Dismissed duplicate wishlist item ...` и `Failed to orchestrate MAIN_CI_RECOVERY wishlist`), коммит `fix(d002,d008): prevent merging pending/MAIN_CI_RECOVERY wishlists into decompositionRefused survivors` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §49. P0 Work Order #47 (Следующий в очереди после WO #46 — `D003`/`D008` — Удаление хардкода тестов `knowledge-base-crie` из `ContinuousOrchestrationService.extractFailingMainCiTests` и зачистка мусорных вишлистов `eneik-factory-v2`, 2026-12-02 16:08 UTC)

- **Основание (диагностика L1 `16:06 UTC`):**
  - В `ContinuousOrchestrationService.java:1197-1201` и `:1228-1231` метод `extractFailingMainCiTests(...)` при пустом `target/surefire-reports` и отсутствии совпадений подставляет захардкоженные имена тестов чужого продукта `knowledge-base-crie` (`TelemetryMetricsServiceTest`, `InternalServiceTest`, `InternalServiceSanitizationTest`), а в `:1164` вшивает `(e.g. TelemetryMetricsService, InternalService)` в текст `MAIN_CI_RECOVERY`.
  - В `eneikdru/eneik-factory-v2` (на `main`, run `46484109091`) этих классов нет, из-за чего воркеры получают ложную цель.
  - В БД для `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) в `pending` висят мусорный чужой вишлист `7b50460f-235c-4949-951e-5a59aa32ade0` (`frontend/src/App.svelte`, `2026-08-22`) и отравленный `e72db828-7c5b-417d-bc2b-0e5303cd2ba5` (`TelemetryMetricsServiceTest, InternalServiceTest`).
- **Философское основание (RAG):** `SOL_KRIPKE_01_RIGID_API_REFERENT` / `GARET_EVANS_01_RIGID_API_REFERENT` (`D003 Contract drift`), `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`).
- **Обязательные изменения L2 (строго 1 механизм — `ContinuousOrchestrationService.extractFailingMainCiTests` + штатная API-зачистка вишлистов с `X-API-Key` из `.env`):**
  1. Убрать хардкод `TelemetryMetricsServiceTest`, `InternalServiceTest`, `InternalServiceSanitizationTest` из `extractFailingMainCiTests` (`:1197-1201`, `:1228-1231`) и из шаблона `:1164`; извлекать реальные имена `*Test` из `blockingReason` (общий regex `\b[A-Z][A-Za-z0-9_]*Test\b`) и `surefire-reports`, при отсутствии — возвращать пустой список (`MainBranchTestSuite` в `failingSummary`).
  2. Попперовский тест-заслон (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`): при отсутствии `TelemetryMetricsServiceTest` в `blockingReason` и пустом `surefire-reports` метод НЕ возвращает `TelemetryMetricsServiceTest` / `InternalServiceTest`.
  3. Штатно через API (`PATCH /api/wishlist/{id}/dismiss` с `X-API-Key` из `.env`) перевести в `dismissed` мусорный `7b50460f-235c-4949-951e-5a59aa32ade0` и отравленный `e72db828-7c5b-417d-bc2b-0e5303cd2ba5` (без ручных правок репозитория продукта).
  4. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP` и создание одного чистого `MAIN_CI_RECOVERY` без `TelemetryMetricsServiceTest`.
  5. Коммит `fix(d003,d008): remove hardcoded foreign test names from extractFailingMainCiTests` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §50. P0 Work Order #49 (`D003`/`D008` — Исправление приёма compiler-PR и маршрутизации ретраев для `DEEPSEEK_WORKTREE` в `JulesDispatchService`, 2026-12-02 16:48 UTC)

- **Основание (живая диагностика рантайма `eneikproductionsys-backend-1`, GitHub API `eneikdru/eneik-factory-v2` и кода `EneikProductionSys`):**
  - В `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) `MainHealthCircuitBreaker` держит `state=broken` (`main` красная, `reason=main_ci_red`), а `ContinuousOrchestrationService` ждёт компиляции `MAIN_CI_RECOVERY`-вишлиста `363a8612-403c-4b6e-b7e1-414e194223ef`.
  - Воркер `DEEPSEEK_WORKTREE` (`DeepSeekWorktreeExecutionEngine.java:136`) создаёт `externalSessionId = "deepseek-<sessionUuid>"`, но ветку и PR открывает по `taskId`: `worker/<taskId>` (например, `worker/4806724e-38a3-437d-9ea3-0e86a72c3f8b`, PR `#1170` с валидным JSON `task-plan-*.json`, содержащим `"epics"`).
  - В `JulesDispatchService.java:2843-2858` поиск PR идёт через `GitHubPullRequestService.findOpenPullRequestBySession` / `findMergedPullRequestBySession` только по `externalSessionId` (`sessionUuid`), не находит ветку `worker/<taskId>`, получает пустой `epics` и ложно бракует план как `EMPTY_COMPILER_ANSWER`.
  - При отказе в `JulesDispatchService.java:2937-2938` проверяются только `"LOCAL_AGY"` и `"DEEPSEEK"`, но отсутствует `"DEEPSEEK_WORKTREE"`, из-за чего ретрай уходит во внешний Jules API (`Failed to send compiler-plan correction to Jules session`).
- **Философское основание (RAG):** `GARET_EVANS_01_RIGID_API_REFERENT` / `ALFRED_TARSKIY_19_PERFORMATIVE_COMMIT` (`D003 Contract drift`), `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`).
- **Обязательные изменения L2 (строго 1 механизм — `JulesDispatchService` для `DEEPSEEK_WORKTREE` compiler tasks):**
  1. В `JulesDispatchService` (`:2843-2858`) добавить fallback-поиск open/merged PR по `compilerTask.getId()` (`worker/<taskId>`) для суверенных воркеров (`DEEPSEEK_WORKTREE`, `LOCAL_AGY`, `DEEPSEEK`), когда поиск по `externalSessionId` вернул `Optional.empty()`.
  2. В `JulesDispatchService` (`:2937-2938` и смежных проверках суверенных движков в том же методе) включить `"DEEPSEEK_WORKTREE"` в ветку суверенного ре-кью (закрытие PR, `closeSessionAsNoCode`, `releaseClaimToQueue`), чтобы ретрай никогда не уходил во внешний Jules API.
  3. Попперовский тест-заслон (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`): воспроизвести `DEEPSEEK_WORKTREE` compiler task с `externalSessionId = "deepseek-..."` и PR на ветке `worker/<taskId>` (содержит валидный `epics`), подтвердить, что план принимается (не `EMPTY_COMPILER_ANSWER`), и при отклонении плана `"DEEPSEEK_WORKTREE"` уходит в суверенный ре-кью без вызова `julesApiClient.sendMessage`.
  4. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d003,d008): support DEEPSEEK_WORKTREE task branch PR lookup and retry routing` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §51. P0 Work Order #50 (`D002`/`D008` — Устранение вечного тупика `hasActiveWishlist` для `decompositionRefused()` и мёртвых `converted_to_task` в `ContinuousOrchestrationService`, 2026-12-02 18:10 UTC)

- **Основание (патруль L1 `wake_l1_diagnose`, `eneik-factory-v2` `a5e92846-907c-4f8a-ae55-f7f85403e7ab`):**
  - После принятия **P0 WO #49** (`62751fe8`) продукт `eneik-factory-v2` остаётся в вечном тупике `BLOCKED_BY_MAIN_CI` (`done=63, queued=0, in_progress=0, claimed=0, pending_review=0, failed=1149`, `flow-core`: `pendingWishlist=0, compilingWishlist=0, systemStatus=idle_no_actionable_work`).
  - В живых логах `eneikproductionsys-backend-1` (`16:58–18:06 UTC`) каждые ~75с повторяется цикл: `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1143`) пишет `MAIN_CI_RECOVERY wishlist already pending/compiling` и вызывает `projectFlowService.orchestrate(...)`, но в `ProjectFlowService` за 2 часа не запускается ни одна компиляция.
  - **Корневая причина:** вишлист `363a8612-403c-4b6e-b7e1-414e194223ef` (`source=self_falsification`, `status=pending`) до фикса WO #49 попал в `decompositionRefused() == true` (`clampCompileCeilingOnEmptyCompilerAnswer`). Из-за этого `WishlistEntity::movable` (`!decompositionRefused()`) возвращает `false`, и `ProjectFlowService.executeOrchestrate` (`:943`) его пропускает. Однако `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1136-1140`) и `triggerPerpetualAutopoiesisEvolution()` (`:1317-1321`) проверяют только `status IN (pending, compiling, converted_to_task)` **без** фильтра `!w.decompositionRefused()` (и считают `converted_to_task` активным даже при отсутствии живых задач), из-за чего новый `MAIN_CI_RECOVERY` никогда не создаётся.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` / `GILBERT_RAYL_03_CATEGORY_ERROR_SCAN` — поглощающий отказ `decompositionRefused` и завершённый `converted_to_task` без живых задач не могут имитировать активный recovery-процесс), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `ContinuousOrchestrationService`):**
  1. В `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1136-1140`) и `triggerPerpetualAutopoiesisEvolution()` (`:1317-1321`) считать вишлист активным только если:
     - `!w.decompositionRefused()`, И
     - для `WishlistStatus.pending` / `WishlistStatus.compiling` — `w.movable()` (или явная проверка `status == pending || status == compiling`), а для `WishlistStatus.converted_to_task` — только если у него реально есть хотя бы одна нетерминальная задача (`queued`, `claimed`, `in_progress`, `review`, `pending_review`) в проекте (если все задачи терминальные/упали — `converted_to_task` больше не блокирует создание нового recovery-вишлиста).
  2. Попперовские тесты-заслоны (`Gate`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):
     - `(a)` при наличии `pending` `MAIN_CI_RECOVERY` вишлиста с `decompositionRefused() == true` (`compileAttempts >= compileAttemptCeiling` и `lastCompileReachedAt != null`) `recoverFailingMainCi()` НЕ считает его активным и создаёт новый `MAIN_CI_RECOVERY` wishlist;
     - `(b)` при наличии `converted_to_task` `MAIN_CI_RECOVERY` вишлиста и отсутствии активных задач (`queued`/`in_progress`/`review`) `recoverFailingMainCi()` НЕ блокируется и создаёт новый `MAIN_CI_RECOVERY` wishlist (и аналогичный заслон для `triggerPerpetualAutopoiesisEvolution()`).
     - Прогнать релевантный тест-набор (`ContinuousOrchestrationService*Test`) + `DennettAutonomyFalsificationTest` (`100% GREEN`).
  3. Штатно через API (`PATCH /api/wishlist/363a8612-403c-4b6e-b7e1-414e194223ef/dismiss` с `X-API-Key` из `.env`) перевести застрявший `363a8612` в `dismissed`, пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP` и убедиться в логах, что новый `MAIN_CI_RECOVERY` создан и ушёл в компиляцию/диспатч.
  4. Коммит `fix(d002,d008): ignore decompositionRefused and terminal converted_to_task wishlists in recovery guards` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §52. P0 Work Order #51 (`D001`/`D003`/`D008` — Устранение вымышленного референта `MainBranchTestSuite` в `ContinuousOrchestrationService`, 2026-12-02 19:54 UTC)

- **Основание (живые логи `eneikproductionsys-backend-1` и GitHub tree `eneikdru/eneik-factory-v2`, `19:40–19:52 UTC`):**
  - Хотя тупик `idle_no_actionable_work` снят и часть PR (#1193–#1199) мёржится (часть как `no-code`), `eneik-factory-v2` (`a5e92846-907c-4f8a-ae55-f7f85403e7ab`) остаётся в `BLOCKED_BY_MAIN_CI` (`28 requirement(s) not yet on main`).
  - Практически все 28 требований носят имена `Build falsification harness and repair MainBranchTestSuite failures`, `Patch MainBranchTestSuite assertions and underlying services`, и воркеры `DeepSeekWorktreeExecutionEngine` массово терпят крах (`SCOPE_INSUFFICIENT: missing [src/test/java/com/eneik/factory/MainBranchTestSuite.java, ...]` → `ClaimService Mechanism #13 (4B): terminated from queue into blocked (NEEDS_RECOMPILATION)` — 12+ задач за 11 минут, плюс `COMPILATION ERROR` в попытках сгенерировать `MainBranchTestSuite.java` с нуля).
  - **Корневая причина:** в [ContinuousOrchestrationService.java:1115](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/ContinuousOrchestrationService.java#L1115) при пустом списке `failingTests` (`extractFailingMainCiTests` не находит `*Test` в `blockingReason` или локальном `target/surefire-reports`) подставляется **вымышленное имя класса `"MainBranchTestSuite"`**, которого физически нет в репозитории `eneik-factory-v2` (проверено по `git/trees/main`: 226 файлов, `MainBranchTestSuite.java` отсутствует).
- **Философское основание (RAG):** `D001 Semantic drift` / `D003 Contract drift` (`GARET_EVANS_01_RIGID_API_REFERENT`: запрет подстановки вымышленного имени класса вместо реального референта CI), `D010 Data lineage loss` (`SABINA_LEONELLI` / `ANGELA_POTOCHNIK`), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`).
- **Обязательные изменения L2 (строго 1 механизм — `ContinuousOrchestrationService`):**
  1. В `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1114-1115`) убрать вымышленный фолбэк `"MainBranchTestSuite"`. Когда `failingTests.isEmpty()`, использовать реальный контекст сбоя (`flowSnapshot.snapshot().blockingReason()` или нейтральное описание `"main branch CI verification (mvn test)"` без фабрикации несуществующего `.java`-класса).
  2. Обогатить `extractFailingMainCiTests` / описание `MAIN_CI_RECOVERY` wishlist так, чтобы в постановке явно требовалась диагностика и починка **существующих** тестов/сборки (`mvn test`) без требования несуществующего `MainBranchTestSuite.java`.
  3. Попперовский тест-заслон (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`, `ContinuousOrchestrationServiceTest`): воспроизвести `recoverFailingMainCi()` при `isRed=true` и пустом `failingTests` и подтвердить, что созданный `MAIN_CI_RECOVERY` wishlist **не содержит** строку `"MainBranchTestSuite"` ни в `title`, ни в `description`.
  4. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d001,d003,d008): remove fictional MainBranchTestSuite referent from ContinuousOrchestrationService` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.
- **Следующий кандидат после WO #51:** `WO #52` (`DeepSeekWorktreeExecutionEngine` — обработка смешанного `SCOPE_INSUFFICIENT` с existing + greenfield файлами, если останется актуальным после снятия `MainBranchTestSuite`). — **WO #51 ПРИНЯТО L1 (`cbc1e699`, `AESTHETIC_PASS`, 2026-12-02 20:07 UTC).**


---

## §53. P0 Work Order #52 (`D002`/`D008`/`D013` — Устранение провала смешанного `SCOPE_INSUFFICIENT` в `DeepSeekWorktreeExecutionEngine`, 2026-12-02 20:07 UTC)

- **Основание (живые логи `eneikproductionsys-backend-1`, `20:04:34Z`, задача `a017a1ab-7631-4b7b-8170-e8a483b155b4`):**
  - Когда воркер `DeepSeekWorktreeExecutionEngine` получает `SCOPE_INSUFFICIENT` со **смешанным** списком `missingFiles` (одновременно существующие в `repoFiles` и новые same-stack greenfield-файлы), на draft #1 срабатывает ветка read-only context expansion (`contextExpansionUsed = true`, [DeepSeekWorktreeExecutionEngine.java:221-242](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/worker/DeepSeekWorktreeExecutionEngine.java#L221-L242)).
  - На draft #2 (если воркер повторяет смешанный список) ветка greenfield retry ([DeepSeekWorktreeExecutionEngine.java:246](file:///opt/EneikProductionSys/src/main/java/com/eneik/production/services/worker/DeepSeekWorktreeExecutionEngine.java#L246)) требует `allMissingNonExistent == true`, из-за чего она **пропускается**, и задача немедленно умирает в `SCOPE_INSUFFICIENT` → `blocked (NEEDS_RECOMPILATION)`.
- **Философское основание (RAG):** `D002` (`INVALID_STATE` / `GILBERT_RAYL_03_CATEGORY_ERROR_SCAN`: смешанный запрос существующего контекста и нового greenfield-файла не равен терминальному отказу), `D008` (`KARL_POPPER_01_FALSIFICATION_HARNESS`), `D013` (`RUNTIME_DRIFT`).
- **Обязательные изменения L2 (строго 1 механизм — `DeepSeekWorktreeExecutionEngine`, subtraction-first без лишних обёрток):**
  1. Сохранить инвариант draft #1 read-only context expansion (`!contextExpansionUsed && !existingMissingPaths.isEmpty()`): `scopeExpanded` остаётся `false` (существующий тест `DeepSeekWorktreeExecutionEngineTest` на `verify(mockEnforcer, never()).enforce(eq(tempDir), eq(task), anyList())` обязан оставаться зелёным).
  2. В ветке greenfield retry (`!poisonedCrossStack && !greenfieldRetryUsed`, `:246`) заменить жёсткое условие `allMissingNonExistent` на выделение именно отсутствующих в `repoFiles` путей (`nonExistentMissingPaths`) и их фильтрацию через `filterSafeGreenfieldPaths(...)`: если `safeGreenfieldPaths` не пуст (включая смешанный список на draft #2 после `contextExpansionUsed == true`), допускать `safeGreenfieldPaths` в `declaredScope` и выполнять ограниченный 1-шаговый greenfield retry (`maxAttempts <= MAX_DRAFT_ATTEMPTS`).
  3. Сохранить `isCrossStackPoisonedScope` (Mechanism #13 / 4B, Belnap `FALSE`, 0 retries) и `DennettAutonomyFalsificationTest` `100% GREEN`.
  4. Попперовский тест-заслон в `DeepSeekWorktreeExecutionEngineTest` (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`): воспроизвести смешанный `SCOPE_INSUFFICIENT` (existing + non-existent same-stack файл на draft #1 → смешанный `SCOPE_INSUFFICIENT` на draft #2 → `SUFFICIENT` на draft #3), подтвердить успешное восстановление и прохождение `DeepSeekWorktreeExecutionEngineTest` + `DennettAutonomyFalsificationTest`.
  5. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d002,d008,d013): handle mixed existing and greenfield paths in SCOPE_INSUFFICIENT retry` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §54. P0 Work Order #53 (`D002`/`D003`/`D008`/`D013` — Разблокировка PR `LOCAL_AGY` и анти-дубликат `MAIN_CI_RECOVERY`, 2026-12-02 20:47 UTC)

- **Статус:**
  - [x] **Такт 1 (P0-A):** закрыт (`a85e0afe`, `22/22 GREEN`, проверено в живом рантайме: PR `#1221`, `#1225`, `#1235` переходят в `pending_review`).
  - [ ] **Такт 2 (P0-B — ТЕКУЩИЙ ТАКТ L2):** анти-дубликат `MAIN_CI_RECOVERY` в `ContinuousOrchestrationService.java:1125+`.
- **Обязательные изменения L2 (Такт 2 / P0-B):**
  1. В `ContinuousOrchestrationService.java:1125+`: при проверке `MAIN_CI_RECOVERY ... already in flight` учитывать `claimed` и `pending_review` (в дополнение к `queued`/`in_progress`/`review`), проверять принадлежность нетерминальных задач по `wishlistId`/`tocConstraintRef = "MAIN_CI_RECOVERY"` (а не только по `task.getTitle()`), а также не создавать новый `MAIN_CI_RECOVERY` wishlist при наличии открытого/ожидающего ревью recovery-PR.
  2. Попперовский тест-заслон в `ContinuousOrchestrationServiceTest` (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`): воспроизвести задачу в статусе `claimed` / `pending_review`, рождённую от `MAIN_CI_RECOVERY` (в том числе с продуктовым заголовком), и подтвердить, что дубль `MAIN_CI_RECOVERY` не создаётся.
  3. Пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP`, коммит `fix(d008,d013): deduplicate in-flight MAIN_CI_RECOVERY tasks across claimed and pending_review` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.


---

## §55. P0 Work Order #54 (`D002`/`D003`/`D008`/`D013` — Запрет ложного `AUDIT_READY`, честная эскалация моделей и устранение таймаута `/internal/tasks/status-counts`, 2026-12-02 21:03 UTC)

- **Основание:** Срочная директива Оператора `2026-12-02 20:54 UTC` ([OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md)) и диагностика L1 ([INCIDENT_DIAGNOSIS_2026-12-02_WO54_FALSE_AUDIT_READY_ESCALATION_LATENCY.md](file:///opt/EneikProductionSys/docs/reports/INCIDENT_DIAGNOSIS_2026-12-02_WO54_FALSE_AUDIT_READY_ESCALATION_LATENCY.md)).
- **Порядок выполнения:** строго **после** закрытия `WO #53 (Такт 2 / P0-B)`, по одному механизму за такт.

### §55.1. Такт 1 (WO #54-A — Контур `AUDIT_READY` и эскалации моделей в `scripts/`)
1. **`scripts/autonomous_factory_relay.py` (`should_mark_audit_ready`, `mark_audit_ready_if_needed`, строки `256–264`, `319–343`):**
   - Удалить хардкод старого продукта `dmitryefremov-site` из `mark_audit_ready_if_needed()`.
   - Запретить авто-перевод `MANAGER_STATE.md` в `STATUS: AUDIT_READY`, если по активному продукту `eneik-factory-v2` (`model_escalation.get_active_project_id()`) отсутствует реальный прогресс (`done + pending_review` не подтверждён / `<= 0` или нет недавнего движения) либо в свежих логах `eneikproductionsys-backend-1` присутствуют активные зацикливания (`did not pass the quality gate`, повторяющиеся создания `MAIN_CI_RECOVERY`).
2. **`scripts/eneik_model_escalation.py` (`evaluate_escalation`, строки `172–186`):**
   - Убрать сброс `last_progress_ts` и понижение `high -> medium` от одного факта коммита в `src/`/`scripts/` (`code_progressed`), если продуктовый счётчик `(done + pending_review)` по `eneik-factory-v2` **не вырос** (`product_progressed == False`).
   - Обновлять `last_code_commit` только информационно, не сбрасывая таймер застоя без `product_progressed`.
3. **Попперовские тесты-заслоны (`python3 -m unittest scripts/test_model_policy_and_budget.py`):**
   - Обновить/добавить тесты: (a) коммит в `src/`/`scripts/` при неизменном `product_progress_count` НЕ сбрасывает таймер застоя и при достижении порога переводит в `high`; (b) `mark_audit_ready_if_needed()` / `should_mark_audit_ready()` блокирует `AUDIT_READY` при отсутствии продуктового прогресса `eneik-factory-v2` или наличии циклов ошибок.
4. **Фиксация:** коммит `fix(d008,d013): require active product progress for AUDIT_READY and model escalation reset` + отчёт в `docs/reports/PROGRAMMER_STATE.md`.

### §55.2. Такт 2 (WO #54-B — Оптимизация `GET /internal/tasks/status-counts`)
1. **`src/main/java/com/eneik/production/repositories/TaskRepository.java` + `src/main/java/com/eneik/production/controllers/InternalTaskController.java` (`:94-104`):**
   - Заменить цикл из 9 последовательных `taskRepository.countByProjectIdAndStatus(projectId, status)` на единый агрегирующий запрос `SELECT t.status, COUNT(t) FROM TaskEntity t WHERE t.projectId = :projectId GROUP BY t.status` под `@Transactional(readOnly = true)` с сохранением прежнего формата ответа `Map<String, Long>` (ненулевые статусы).
2. **Попперовский тест-заслон (`InternalTaskControllerTest`, Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
   - Проверить возврат корректных счётчиков за один вызов агрегирующего метода репозитория (а не 9 последовательных запросов) и зелёный прогон `InternalTaskControllerTest` + `DennettAutonomyFalsificationTest`.
3. **Выкат и живая проверка:** пересобрать `backend` (`docker compose up -d --build backend`), проверить `/actuator/health -> UP` и фактическое время ответа `GET /internal/tasks/status-counts?projectId=a5e92846-907c-4f8a-ae55-f7f85403e7ab` (`< 500ms`), убедиться в логах, что `eneik-factory-v2` стабильно двигает задачи в `pending_review`/`done` без дублей.
4. **Фиксация:** коммит `perf(d013): aggregate /internal/tasks/status-counts in single GROUP BY query` + отчёт (`<= 20` строк) в `docs/reports/PROGRAMMER_STATE.md`.

> **ПРИМЕЧАНИЕ L1 (`2026-12-02 21:25 UTC`):** По директиве Оператора `21:10 UTC` + `21:20 UTC` (`ops / Claude Opus 5.5`) **WO #54-A и WO #54-B (§55) отложены** до вывода `main` продукта `eneik-factory-v2` в зелёный статус. Немедленный активный наряд L2 — **§56 (WO #55-A → #55-B → #55-C → #55-D)**.

---

## §56. P0 Work Order #55 (`D002`/`D003`/`D008`/`D010` — Зелёный `main` `eneik-factory-v2` и инвариант «одна цель = один живой PR», 2026-12-02 21:25 UTC)

- **Основание:** Директивы Оператора (`ops / Claude Opus 5.5`) от `2026-12-02 21:10 UTC` и `2026-12-02 21:20 UTC` ([OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md)) и форензика L1 ([INCIDENT_DIAGNOSIS_2026-12-02_WO55_MAIN_GREEN_ONE_GOAL_ONE_PR.md](file:///opt/EneikProductionSys/docs/reports/INCIDENT_DIAGNOSIS_2026-12-02_WO55_MAIN_GREEN_ONE_GOAL_ONE_PR.md)).
- **Жёсткий регламент L2:**
  - Выполнять **строго по одному WO за такт: `A → B → C → D`**.
  - **Тест-заслон (Поппер D008)** в Docker Maven (`maven:3.9.9-eclipse-temurin-21`, `-m 2g`) + пересборка `backend` (`docker compose up -d --build backend`) обязательны.
  - **Обязательное закрытие каждого такта:** в `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк) приводить **живое свидетельство из продукта** (`eneikdru/eneik-factory-v2`): номер PR, статус CI `main`, число открытых PR. Зелёного `mvn test` фабрики недостаточно.

### §56.1. Такт 1 — WO #55-A: Разблокировать `main` детерминированным брифом коллизии (`ContinuousOrchestrationService` + `GitHubPullRequestService`)
1. **Детерминированный сборщик брифа коллизий (код фабрики, НЕ LLM):**
   - В `GitHubPullRequestService` (рядом с `listDirectoryFiles` `:621` / `highestFlywayVersion` `:564`) добавить чтение списка файлов `src/main/resources/db/migration` на `main` (и при необходимости `src/test`), определение групп файлов с одинаковым префиксом версии `V<N>__`, чтение их содержимого и извлечение списка `CREATE TABLE ...` для каждого файла, а также поиск тестов в `src/test`, ссылающихся на имена файлов из коллизионных групп.
2. **Интеграция в `ContinuousOrchestrationService.recoverFailingMainCi()` (`:1108+`):**
   - При красном `main` включать в `content` / `acceptanceCriteria` / `dod` создаваемого `MAIN_CI_RECOVERY` wishlist **детерминированный бриф коллизии** (все группы `V<N>__` с `> 1` файлом, `CREATE TABLE` каждого файла и затронутые тесты в `src/test`).
   - Явная инструкция воркеру: **консолидировать** каждую группу в одну миграцию с канонической схемой (`union` таблиц без конфликтов имён), удалить лишние файлы группы и перепривязать контрактные тесты на канонический файл. **Переименование лишних миграций на новые версии категорически запрещено.**
3. **Попперовский тест-заслон (`ContinuousOrchestrationServiceTest` + `GitHubPullRequestServiceTest`):**
   - Мок `GitHubPullRequestService` с группой коллизий `V20261129223435304__*` (несколько файлов с `CREATE TABLE`) и ссылкой в `src/test`: бриф `MAIN_CI_RECOVERY` детерминированно содержит группу, имена таблиц, ссылки на тесты и запрет переименования.
4. **Живое свидетельство и фиксация:** пересобрать `backend`, дождаться/проверить созданный `MAIN_CI_RECOVERY` PR в `eneikdru/eneik-factory-v2` и статус CI `main` (`success`). Коммит `feat(d003,d008): assemble deterministic Flyway collision brief in MAIN_CI_RECOVERY`.

### §56.2. Такт 2 — WO #55-B: Инвариант «одна цель = один живой PR» (`OpsAuditorService` + закрытие PR при `failed`/`retired`)
1. **Закрытие открытых PR при уходе задачи в `failed`/`retired`:**
   - В местах перевода задачи в `TaskStatus.failed` или retirement (`ClaimService`, `JulesDispatchService`, `AutoMergeService` — через единый helper, например в `BranchGarbageCollectorService` / `GitHubPullRequestService`) закрывать открытый PR задачи на GitHub с комментарием-ссылкой на причину/преемника.
2. **Свежая Flyway-версия и дедуп по `(featureId, role)` в `OpsAuditorService` (`:296-300`, `:693-762`):**
   - В `createTargetedRecoveryTask`: вырезать унаследованную строку `MANDATORY Flyway version ...` (вплоть до `Do NOT scan...` / конца абзаца) из `failedTask.getDescription()` и генерировать **свежую** версию (через общий метод резервации, как `TechnicalLeadCompiler.reserveNextFlywayVersion` `:422`).
   - В `hasOpenRecoveryTaskFor` (`:296-300`) и дедупе open PR: дедуплицировать recovery по `(featureId, role)` (а для задач без `featureId`, например `Test Coverage`, по нормализованной цели/роли), а не только по `failedTaskId`.
3. **Попперовский тест-заслон (`OpsAuditorServiceTest`):**
   - Цепочка из 3 последовательных recovery-попыток даёт 3 **разные** `MANDATORY Flyway version` и ровно **1** открытый PR (предыдущие закрываются при `failed`/`retired`).
4. **Живое свидетельство и фиксация:** пересобрать `backend`, зафиксировать в `PROGRAMMER_STATE.md` снижение числа открытых PR (в т.ч. закрытие дублей `Test Coverage`) и статус `main`. Коммит `fix(d002,d003): enforce one-goal-one-live-PR and fresh Flyway version on recovery`.

### §56.3. Такт 3 — WO #55-C: Слияние проверяет результат, а не ветку (`AutoMergeService` + `GitHubPullRequestService`)
1. **Гейт красного `main` в `AutoMergeService.executeMerge` (`:1091+`):**
   - Если `mainHealthCircuitBreaker != null && mainHealthCircuitBreaker.isMainBroken(project)` (`main` красный), разрешать merge **только** PR с `MAIN_CI_RECOVERY`; любые другие PR не сливать.
2. **Сверка `db/migration` PR против текущего `main` перед `mergePullRequest`:**
   - Если PR добавляет/изменяет файлы в `src/main/resources/db/migration/`, сверять его версии `V<N>__` и имена `CREATE TABLE` с текущим `main` (используя `GitHubPullRequestService.listDirectoryFiles` / `highestFlywayVersion` + содержимое миграций `main`). При любой коллизии версии или имени таблицы — отказ от merge и возврат PR на rebase.
3. **Попперовские тесты-заслоны (`AutoMergeServiceTest`):**
   - `(a)` При `isMainBroken == true` обычный PR не мержится, `MAIN_CI_RECOVERY` PR мержится.
   - `(b)` PR с конфликтующей `V<N>__` или дублирующей `CREATE TABLE` против `main` не мержится и отправляется на rebase.
4. **Живое свидетельство и фиксация:** пересобрать `backend`, проверить `AutoMergeService` на живых PR `eneik-factory-v2`, зафиксировать PR `#`, статус `main` и число открытых PR. Коммит `fix(d003,d008): gate AutoMerge on main health and Flyway/table collision check`.

### §56.4. Такт 4 — WO #55-D: Служебные записи `.eneik/records/task-plan-*.json` вне репозитория продукта
1. **Перенос хранения `task-plan-*.json` в БД фабрики:**
   - В `ProjectFlowService` (`:3001`, `:3824`), `JulesDispatchService` (`:2843+`) и `GitWorktreeExecutionManager` (`:517-546`): перестать коммитить `.eneik/records/task-plan-*.json` в ветки продукта, сохраняя/читая план компиляции в БД/локальном хранилище фабрики.
2. **Удаление цикла `chore: remove orchestrator bookkeeping`:**
   - Удалить `ProjectFlowService.purgeOrchestratorRecordsFromMain` (`:1591-1610`, коммитящий `"chore: remove orchestrator bookkeeping from the product (onto-separation)"` в `main`).
3. **Попперовский тест-заслон + живое свидетельство:** тест на отсутствие коммитов `.eneik/records/task-plan-*` в продукт; в `main` `eneikdru/eneik-factory-v2` `0` новых коммитов только с `.eneik/` и `0` коммитов `remove orchestrator bookkeeping`. Коммит `refactor(d010,d013): store task-plan records in factory DB and remove bookkeeping purge loop`.


---

## §57. P0 Work Order #60-B (`D008`/`D003`/`D013` — Завершение контура реальной локальной JUnit-верификации воркеров, извлечение Surefire-фидбека, `maxAttempts=4` и `AutoMergeService.isMainCiRecoveryPr`, 2026-12-03 01:05 UTC)

- **Основание:** Срочная директива Оператора от `2026-12-03 00:50 UTC` ([OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md)) и диагностика L1 после коммита `996bbb6f` (который закрыл первую часть — `LocalVerificationRunner.java` -> `mvn test` и `isNonJavaAssetOrContractScope`).
- **Незакрытый контракт (проверено в коде на `HEAD 996bbb6f`):**
  1. `scripts/sovereign_host_bridge.py:533`: fallback `build_command = payload.get("command") or ["mvn", "test-compile"]` всё ещё запускает `test-compile` вместо `mvn test`.
  2. `src/main/java/com/eneik/production/services/worker/agy/LocalAgyWorktreeExecutionEngine.java:259,532` (`truncateLogs(vResult.output(), 500)`) и `src/main/java/com/eneik/production/services/worker/DeepSeekWorktreeExecutionEngine.java:364,894` (`truncateLogs(vResult.output(), 500)`): при падении `mvn test` воркер получает либо хвост `MojoFailureException`, либо начало `Scanning for projects...`, не видя реальных падений Surefire/компилятора.
  3. `LocalAgyWorktreeExecutionEngine.java:191` (`maxAttempts = 3`) и `DeepSeekWorktreeExecutionEngine.java:55` (`MAX_DRAFT_ATTEMPTS = 3`): после `Dennett Dynamic Scope Expansion` на draft #1 остаётся лишь 1 ретрай после первого прогона тестов (требуется `maxAttempts = 4`).
  4. `src/main/java/com/eneik/production/services/AutoMergeService.java:1392-1402` (`isMainCiRecoveryPr`): проверяет `sourceWishlistId` в `wishlistRepository`, но не проверяет `reviewTask.getPayload().path("toc_constraint_ref")` на `"MAIN_CI_RECOVERY"`.
- **Философское основание (RAG):** `KARL_POPPER_01_FALSIFICATION_HARNESS` (`D008 False green`), `GARET_EVANS_01_RIGID_API_REFERENT` (`D003 Contract drift`), `D013 Runtime drift`.
- **Обязательные изменения L2 (строго доводка контура верификации `WO #60-B`):**
  1. В `scripts/sovereign_host_bridge.py:533`: заменить fallback `["mvn", "test-compile"]` на `["mvn", "test"]`.
  2. В `LocalAgyWorktreeExecutionEngine.java` и `DeepSeekWorktreeExecutionEngine.java`:
     - Собирать `reflectionFeedback` из реальных строк падений Surefire/компилятора (`<<< FAILURE!`, `<<< ERROR!`, `AssertionFailedError`, `Failures:`, `[ERROR]`) с ограниченным контекстом, а не слепыми первыми/последними 500 символами.
     - При `Dennett Dynamic Scope Expansion` разрешать `maxAttempts = 4` (в `LocalAgyWorktreeExecutionEngine` и `DeepSeekWorktreeExecutionEngine`).
  3. В `AutoMergeService.isMainCiRecoveryPr` (`:1392-1402`): поддержать распознавание `MAIN_CI_RECOVERY` по `reviewTask.getPayload().path("toc_constraint_ref")` (строго через Jackson/JsonNode без падений на пустом/невалидном JSON).
  4. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Worktree с компилирующимся кодом, падающим JUnit-тестом и только `.sql` в `fileScope` обязан получать `passed() == false` в `LocalVerificationRunner`.
     - Excerpt фидбека в `LocalAgyWorktreeExecutionEngine` и `DeepSeekWorktreeExecutionEngine` обязан содержать `AssertionFailedError` / `<<< FAILURE!`, а не только `MojoFailureException` или `Scanning for projects...`.
     - Тест на `AutoMergeService.isMainCiRecoveryPr` с `payload.toc_constraint_ref == "MAIN_CI_RECOVERY"` и `DennettAutonomyFalsificationTest` (`100% GREEN`).
  5. **Выкат и живое свидетельство по продукту (`eneikdru/eneik-factory-v2`):**
     - Пересобрать `backend` (`docker compose up -d --build backend`), подтвердить `:8080/actuator/health -> ok/UP`, `ProxyLeakTask = 0`.
     - Привести в `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк) живое свидетельство: номер выпущенного `MAIN_CI_RECOVERY` PR (с зелёным `Backend Verification`), его слияние `AutoMergeService`, статус `main` CI `success` (`0` коллизий Flyway) и актуальное число открытых PR.
     - Семантический коммит: `fix(d008,d003): extract Surefire failure feedback, raise scope-expanded maxAttempts to 4, and fix host bridge/AutoMerge MAIN_CI_RECOVERY`.


---

## §58. P0 Work Order #61 (`D010`/`D003`/`D008`/`D013` — Восстановление родословной `MAIN_CI_RECOVERY` (`W_root -> W_slice -> Task`), снятие `110KB`-обрезки в `sovereign_host_bridge` и детекция тестов по префиксу версии Flyway, 2026-12-03 04:12 UTC)

- **Основание:** Срочная директива Оператора от `2026-12-03 04:06 UTC` ([OPERATOR_DIRECTIVES.md](file:///opt/EneikProductionSys/docs/reports/OPERATOR_DIRECTIVES.md)) и диагностика L1 ([INCIDENT_DIAGNOSIS_2026-12-03_WO61_MAIN_CI_RECOVERY_LINEAGE_AND_BRIDGE.md](file:///opt/EneikProductionSys/docs/reports/INCIDENT_DIAGNOSIS_2026-12-03_WO61_MAIN_CI_RECOVERY_LINEAGE_AND_BRIDGE.md)).
- **Философское основание (RAG):** `D010` (Голдман — сохранение каузальной родословной артефактов), `D003` (Эванс/Леонелли — контракт `toc_constraint_ref` и `FlywayCollisionBrief`), `D008` (Поппер — сквозной заслон), `D013` (Runtime drift — рестарт `eneik-sovereign-bridge.service`).
- **Обязательные изменения L2 (строго без ручных правок продукта `eneik-factory-v2`):**
  1. **Сохранение родословной `W_root -> W_slice -> Task`:**
     - В `ContinuousOrchestrationService.recoverFailingMainCi` (`:1183`): при наличии непустого `collisionBrief` ставить `wishlist.setSourceRoleTag("BARCAN-TAG-08")` вместо `"BARCAN-TAG-06"`.
     - В `ProjectFlowService.buildTaskGraphForOneEpic` / `compileSliceMetadata` (`:3198-3236`, `:3370-3423`): если корневой `wishlist` имеет `"MAIN_CI_RECOVERY".equals(wishlist.getTocConstraintRef())`, принудительно сохранять `"MAIN_CI_RECOVERY"` в `W_slice.tocConstraintRef` (не позволяя `slice.tocConstraintRef()` / `"TOC-CONSTRAINT-DECOMPOSITION"` его перезатереть).
     - В `TechnicalLeadCompiler.createTaskFromWishlist` (`:689`, `:713`): гарантировать штамповку `payload.put("toc_constraint_ref", "MAIN_CI_RECOVERY")`, если у `wishlist` или его `originWishlistId` `tocConstraintRef == "MAIN_CI_RECOVERY"`.
     - В `AutoMergeService.isMainCiRecoveryPr` (`:1392-1406`) и `ContinuousOrchestrationService.isMainCiRecoveryTask` (`:1126-1135`, `:1306-1328`): проверять как `sourceWishlist`, так и `sourceWishlist.getOriginWishlistId()`.
     - В `AutoMergeService.executeMerge` (`:1260-1265`, `:1336`): вызывать `mainHealthCircuitBreaker.invalidate(project)` при успешном слиянии **любого** `MAIN_CI_RECOVERY` PR (включая полностью зелёный PR, когда `checks.successful() == true`).
  2. **Доставка промпта без `110KB`-обрезки (`scripts/sovereign_host_bridge.py:398-496`) и поиск тестов в `GitHubPullRequestService.buildFlywayCollisionBrief` (`:797`):**
     - В `scripts/sovereign_host_bridge.py`: удалить усечение `>110000` байт (`:398-402`), передавать `{"event":"user","message":{"content":prompt}}` через `stdin` в `agy --model <m> --input-format stream-json --output-format stream-json` и **выполнить `systemctl restart eneik-sovereign-bridge.service`**.
     - В `GitHubPullRequestService.buildFlywayCollisionBrief` (`:797`): матчить тесты в `src/test/` по `testEntry.getValue().contains(fileName) || testEntry.getValue().contains(entry.getKey())` (чтобы попадали тесты, ссылающиеся только на префикс версии, например `MeasurementStorageMigrationTest.java`).
  3. **Попперовские тесты-заслоны (Docker Maven `maven:3.9.9-eclipse-temurin-21`, `-m 2g`):**
     - Интеграционный/сервисный тест: `W_root(MAIN_CI_RECOVERY, BARCAN-TAG-06) -> slice(tocConstraintRef перезаписан LLM) -> TaskEntity(title="feat: Test Coverage")` обязан сохранять `toc_constraint_ref = "MAIN_CI_RECOVERY"` и давать `isMainCiRecoveryPr == true`, `rejectByFactoryPokaYoke == false` на diff с `db/migration/*.sql`, а `executeMerge` зелёного `MAIN_CI_RECOVERY` PR обязан вызывать `mainHealthCircuitBreaker.invalidate(project)`.
     - Тест на `GitHubPullRequestService.buildFlywayCollisionBrief`: тест, содержащий только `V20261129223435304` (без полного имени файла), попадает в `refs`.
     - `DennettAutonomyFalsificationTest` — `100% GREEN`.
  4. **Выкат и живое свидетельство по продукту (`eneikdru/eneik-factory-v2`):**
     - Пересобрать `backend` (`docker compose up -d --build backend`), перезапустить `eneik-sovereign-bridge.service` (`systemctl restart eneik-sovereign-bridge.service`), проверить `:8080/actuator/health -> ok/UP`, `ProxyLeakTask = 0`.
     - В `docs/reports/PROGRAMMER_STATE.md` (`<= 20` строк) привести ссылку на **слитый** `MAIN_CI_RECOVERY` PR и зелёный check-run ветки `main` в `eneikdru/eneik-factory-v2` (`0` коллизий Flyway).
     - Семантический коммит: `fix(d010,d003,d008): preserve MAIN_CI_RECOVERY lineage across slices and stream bridge prompts via stdin`.





