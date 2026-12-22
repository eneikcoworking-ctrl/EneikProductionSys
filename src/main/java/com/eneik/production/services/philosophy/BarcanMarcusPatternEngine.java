package com.eneik.production.services.philosophy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-LLM-token (< 5 ms) Ruth Barcan Marcus analytic philosophy pattern engine.
 *
 * Loads the full corpus from {@code docs/philosopher-patterns/philosopher_patterns_index.json}:
 * 13 BARCAN-TAG-00..12 axes, 86 analytic philosophers, 1,720 personal patterns, 104 common ACP-*
 * engineering practices, 12 conflict-prevention rules (CPF-*), and 15 defect classes (D001..D015).
 *
 * Mirrors the deterministic RU/EN stem ontology bridge in sovereign-ops/philosopher_index_lookup.py,
 * bringing zero-token epistemic guardrails and proof obligations directly into the Factory compiler and gates.
 */
@Service
public class BarcanMarcusPatternEngine {

    private static final Logger log = LoggerFactory.getLogger(BarcanMarcusPatternEngine.class);

    private static final Pattern EXPLICIT_DEFECT_RE = Pattern.compile("\\b(D\\d{3})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPLICIT_TAG_RE = Pattern.compile("\\b(BARCAN-TAG-\\d{2})\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_SPLIT_RE = Pattern.compile("[a-zA-Zа-яА-ЯёЁ0-9_-]{3,}");

    private static final Set<String> STOPWORDS = Set.of(
            "the", "and", "for", "with", "from", "that", "this", "not", "are", "was", "were", "have",
            "has", "had", "but", "can", "all", "one", "out", "you", "your", "our", "into", "over",
            "when", "what", "where", "which", "who", "how", "why", "will", "just", "only", "also",
            "more", "some", "any", "its", "для", "как", "что", "это", "эта", "эти", "этот", "все",
            "всё", "или", "если", "уже", "еще", "ещё", "тут", "там", "где", "кто", "чем", "под",
            "над", "без", "про", "так", "вот", "быть", "был", "была", "были", "есть", "нет", "надо",
            "нужно", "можно", "чтобы", "когда", "только", "очень", "просто", "сейчас", "при", "через"
    );

    private record OntologyRule(List<String> stems, List<String> axes, List<String> defects, List<String> tags) {}

    private static final List<OntologyRule> RU_EN_ONTOLOGY = List.of(
            // D001 Semantic drift / meaning / naming / ontology
            new OntologyRule(
                    List.of("смысл", "семант", "термин", "нейминг", "именован", "интерпрет", "онтолог", "сущност", "semantic", "meaning", "naming", "ontology", "terminology"),
                    List.of("language", "interpretation", "naming", "context", "coherence", "ontology"),
                    List.of("D001"),
                    List.of("BARCAN-TAG-00", "BARCAN-TAG-01")),
            // D002 Invalid state / types / schema / crash / bug
            new OntologyRule(
                    List.of("состоян", "невалид", "исключен", "ошибк", "инвариант", "валидац", "state", "invariant", "validation", "type", "exception", "crash"),
                    List.of("types", "validation", "exception", "ontology", "logic"),
                    List.of("D002"),
                    List.of("BARCAN-TAG-00", "BARCAN-TAG-06")),
            // D003 Contract drift / API / routing / migration
            new OntologyRule(
                    List.of("контракт", "схем", "роут", "маршрут", "миграц", "интерфейс", "эндпоинт", "contract", "schema", "api", "endpoint", "migration", "flyway", "openapi"),
                    List.of("contract", "api", "compatibility", "identity", "reference", "naming"),
                    List.of("D003"),
                    List.of("BARCAN-TAG-02", "BARCAN-TAG-05", "BARCAN-TAG-12")),
            // D004 Concurrency / parallel / lock / queue / worker
            new OntologyRule(
                    List.of("параллел", "конкурент", "гонк", "блокировк", "очеред", "воркер", "асинхрон", "коллиз", "parallel", "concurrent", "race", "lock", "queue", "worker", "conflict"),
                    List.of("parallel", "conflict", "ownership", "coordination", "boundary", "commitment", "planning"),
                    List.of("D004"),
                    List.of("BARCAN-TAG-12", "BARCAN-TAG-01", "BARCAN-TAG-06")),
            // D005 Distributed failure / retry / timeout / webhook
            new OntologyRule(
                    List.of("таймаут", "ретрай", "повтор", "сетев", "вебхук", "рассинхрон", "timeout", "retry", "webhook", "distributed", "network", "idempoten"),
                    List.of("causal", "runtime", "status", "evidence", "coordination", "uncertainty"),
                    List.of("D005", "D007", "D013"),
                    List.of("BARCAN-TAG-03", "BARCAN-TAG-04")),
            // D006 Authorization / security / permissions / boundary
            new OntologyRule(
                    List.of("доступ", "авториз", "аутентиф", "токен", "секрет", "безопасн", "уязвим", "запрет", "огранич", "auth", "permission", "security", "token", "rbac", "acl", "boundary"),
                    List.of("authority", "permission", "security", "boundary", "law"),
                    List.of("D006"),
                    List.of("BARCAN-TAG-07", "BARCAN-TAG-10")),
            // D007 Evidence gap / logs / telemetry / proof / metrics
            new OntologyRule(
                    List.of("доказат", "телеметр", "факт", "провер", "метрик", "мониторинг", "диагност", "причин", "evidence", "telemetry", "metric", "audit", "proof", "diagnostic"),
                    List.of("evidence", "epistemic", "truth", "verification", "status"),
                    List.of("D007"),
                    List.of("BARCAN-TAG-07", "BARCAN-TAG-03")),
            // D008 False green / tests / popper / falsification
            new OntologyRule(
                    List.of("тест", "поппер", "фальсифик", "верифик", "гейт", "регресс", "test", "popper", "falsif", "verif", "gate", "regression", "junit", "vitest", "pytest"),
                    List.of("testing", "verification", "counterexample", "truth", "validation"),
                    List.of("D008"),
                    List.of("BARCAN-TAG-00", "BARCAN-TAG-06")),
            // D009 Substitution / localization / translation / alias
            new OntologyRule(
                    List.of("локализац", "кириллиц", "перевод", "подстанов", "язык", "localization", "i18n", "translation", "cyrillic", "alias", "locale"),
                    List.of("substitution", "language", "perception", "reference", "compatibility"),
                    List.of("D009", "D001", "D011"),
                    List.of("BARCAN-TAG-08", "BARCAN-TAG-11")),
            // D010 Data lineage / cache / DB / history / persistence
            new OntologyRule(
                    List.of("кэш", "баз", "postgres", "sqlite", "бэкап", "истор", "lineage", "происхожд", "хранилищ", "cache", "database", "sql", "entity", "repository", "persistence", "storage"),
                    List.of("history", "data", "information", "epistemic", "replay", "truth", "lineage"),
                    List.of("D010"),
                    List.of("BARCAN-TAG-08", "BARCAN-TAG-07", "BARCAN-TAG-05")),
            // D011 Perception / UI / UX / dashboard / frontend
            new OntologyRule(
                    List.of("интерфейс", "дашборд", "панел", "вёрстк", "верстк", "модалк", "кнопк", "экран", "фронтенд", "dashboard", "frontend", "component", "layout", "modal", "button", "screen", "chart", "table"),
                    List.of("perception", "ux", "accessibility", "cognitive", "feedback"),
                    List.of("D011"),
                    List.of("BARCAN-TAG-11", "BARCAN-TAG-03")),
            // D012 Policy / quota / routing / budget / priority
            new OntologyRule(
                    List.of("квот", "лимит", "маршрут", "модел", "бюджет", "токен", "политик", "приоритет", "эконом", "quota", "budget", "routing", "policy", "priority", "kano", "cynefin"),
                    List.of("policy", "cost", "pragmatic", "normative", "value", "planning", "tradeoff"),
                    List.of("D012"),
                    List.of("BARCAN-TAG-06", "BARCAN-TAG-09", "BARCAN-TAG-10")),
            // D013 Runtime / docker / deploy / ci / build
            new OntologyRule(
                    List.of("рантайм", "docker", "докер", "деплой", "сборк", "сервис", "контейнер", "runtime", "deploy", "container", "dockerfile", "pipeline", "ci"),
                    List.of("runtime", "boundary", "causal", "prediction", "integration", "replay"),
                    List.of("D013"),
                    List.of("BARCAN-TAG-05", "BARCAN-TAG-01")),
            // D014 RAG / search / index / hallucination / prompt
            new OntologyRule(
                    List.of("поиск", "индекс", "паттерн", "философ", "галлюцин", "промпт", "контекст", "search", "index", "rag", "hallucinat", "prompt", "barcan", "retrieval"),
                    List.of("epistemic", "information", "evidence", "model", "reference"),
                    List.of("D014"),
                    List.of("BARCAN-TAG-04", "BARCAN-TAG-07")),
            // D015 Aesthetic / design / typography / style / visual
            new OntologyRule(
                    List.of("эстетик", "дизайн", "типографик", "шрифт", "цвет", "визуал", "стил", "анимац", "design", "aesthetic", "typography", "theme", "visual", "css", "style"),
                    List.of("aesthetic", "perception", "ux", "value", "coherence"),
                    List.of("D015"),
                    List.of("BARCAN-TAG-03", "BARCAN-TAG-11"))
    );

    private static final Map<String, List<String>> DEFECT_TO_ACP = Map.ofEntries(
            Map.entry("D001", List.of("ACP-031", "ACP-001")),
            Map.entry("D002", List.of("ACP-002", "ACP-017", "ACP-007")),
            Map.entry("D003", List.of("ACP-011", "ACP-012", "ACP-040")),
            Map.entry("D004", List.of("ACP-016", "ACP-008")),
            Map.entry("D005", List.of("ACP-018", "ACP-015", "ACP-024")),
            Map.entry("D006", List.of("ACP-028", "ACP-029", "ACP-030")),
            Map.entry("D007", List.of("ACP-025", "ACP-027")),
            Map.entry("D008", List.of("ACP-005", "ACP-003")),
            Map.entry("D009", List.of("ACP-031", "ACP-032")),
            Map.entry("D010", List.of("ACP-027", "ACP-039", "ACP-040")),
            Map.entry("D011", List.of("ACP-033", "ACP-035")),
            Map.entry("D012", List.of("ACP-023", "ACP-009")),
            Map.entry("D013", List.of("ACP-038", "ACP-021", "ACP-010")),
            Map.entry("D014", List.of("ACP-004", "ACP-010")),
            Map.entry("D015", List.of("ACP-035", "ACP-006"))
    );

    public record IndexedPattern(
            String patternId,
            String slotKey,
            String name,
            String philosopherNameRu,
            String barcanTag,
            String barcanTagPrefix,
            String defectId,
            String defectClass,
            Set<String> axes,
            String rule,
            String proofObligation,
            String searchableText
    ) {}

    public record CommonPractice(String id, String name, String technique, String whyDefectPreventing) {}

    public record SelectedPattern(
            String patternId,
            String philosopherNameRu,
            String barcanTag,
            String defectId,
            String rule,
            String proofObligation,
            double score
    ) {}

    public record BarcanGuardrailBundle(
            boolean indexLoaded,
            int totalPhilosophers,
            int totalPersonalPatterns,
            int totalCommonPatterns,
            int totalConflictRules,
            long lookupElapsedMs,
            List<String> inferredDefects,
            List<SelectedPattern> patterns,
            List<CommonPractice> commonPractices
    ) {
        public String formatForPrompt() {
            if (patterns.isEmpty() && commonPractices.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Barcan Marcus Epistemic Guardrails (0-token deterministic lookup, ")
                    .append(totalPhilosophers).append(" philosophers / ")
                    .append(totalPersonalPatterns + totalCommonPatterns + totalConflictRules)
                    .append(" corpus entries, ").append(lookupElapsedMs).append(" ms):\n");
            for (CommonPractice acp : commonPractices) {
                sb.append("- [").append(acp.id()).append("] ").append(acp.name())
                        .append(": ").append(acp.technique()).append("\n");
            }
            for (SelectedPattern p : patterns) {
                sb.append("- [").append(p.defectId()).append("/").append(p.barcanTag()).append("] ")
                        .append(p.patternId()).append(" (").append(p.philosopherNameRu()).append("): ")
                        .append(p.rule());
                if (!p.proofObligation().isBlank()) {
                    sb.append(" Proof obligation: ").append(p.proofObligation());
                }
                sb.append("\n");
            }
            return sb.toString();
        }
    }

    private final ObjectMapper objectMapper;
    private volatile boolean initialized = false;
    private volatile boolean indexLoaded = false;
    private volatile Path loadedFromPath;
    private int totalPhilosophers = 0;
    private int totalConflictRules = 0;
    private List<IndexedPattern> patterns = List.of();
    private Map<String, CommonPractice> commonPracticesById = Map.of();

    public BarcanMarcusPatternEngine() {
        this(new ObjectMapper());
    }

    public BarcanMarcusPatternEngine(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public BarcanMarcusPatternEngine(Path explicitIndexPath) {
        this(new ObjectMapper());
        loadFromPath(explicitIndexPath);
    }

    private void ensureLoaded() {
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            Path resolved = resolveIndexPath();
            if (resolved != null) {
                loadFromPath(resolved);
            } else {
                log.warn("BarcanMarcusPatternEngine: philosopher_patterns_index.json not found in candidate paths");
                initialized = true;
            }
        }
    }

    static Path resolveIndexPath() {
        List<Path> candidates = new ArrayList<>();
        String envPath = System.getenv("ENEIK_PHILOSOPHER_INDEX_PATH");
        if (envPath != null && !envPath.isBlank()) {
            candidates.add(Path.of(envPath.trim()));
        }
        String propPath = System.getProperty("eneik.philosopher.index.path");
        if (propPath != null && !propPath.isBlank()) {
            candidates.add(Path.of(propPath.trim()));
        }
        // Live bind-mount inside backend Docker container (docker-compose.yml: .:/app/eneik-system:ro)
        candidates.add(Path.of("/app/eneik-system/docs/philosopher-patterns/philosopher_patterns_index.json"));
        // Host & Docker Maven workspace path
        candidates.add(Path.of("/opt/EneikProductionSys/docs/philosopher-patterns/philosopher_patterns_index.json"));
        // Relative working directory (container WORKDIR /app or local repo root)
        candidates.add(Path.of("docs/philosopher-patterns/philosopher_patterns_index.json"));

        for (Path p : candidates) {
            if (p != null && Files.isRegularFile(p)) {
                return p;
            }
        }
        return null;
    }

    private synchronized void loadFromPath(Path indexPath) {
        try {
            if (indexPath == null || !Files.isRegularFile(indexPath)) {
                initialized = true;
                return;
            }
            JsonNode root = objectMapper.readTree(indexPath.toFile());
            List<IndexedPattern> loadedPatterns = new ArrayList<>(1800);
            Map<String, CommonPractice> loadedCommon = new LinkedHashMap<>();

            JsonNode commonArr = root.path("common_patterns");
            if (commonArr.isArray()) {
                for (JsonNode c : commonArr) {
                    String id = c.path("id").asText("").trim();
                    if (!id.isBlank()) {
                        loadedCommon.put(id, new CommonPractice(
                                id,
                                c.path("name").asText("").trim(),
                                c.path("technique").asText("").trim(),
                                c.path("why_defect_preventing").asText("").trim()
                        ));
                    }
                }
            }

            JsonNode cpfArr = root.path("conflict_prevention_rules");
            int cpfCount = cpfArr.isArray() ? cpfArr.size() : 0;

            JsonNode philosophersArr = root.path("philosophers");
            int philCount = 0;
            if (philosophersArr.isArray()) {
                philCount = philosophersArr.size();
                for (JsonNode phil : philosophersArr) {
                    String tag = phil.path("tag").asText("").trim();
                    String tagPrefix = extractTagPrefix(tag);
                    String nameRu = phil.path("name_ru").asText("").trim();
                    String principle = phil.path("principle").asText("").trim();
                    String focus = phil.path("focus").asText("").trim();

                    JsonNode pArr = phil.path("patterns");
                    if (!pArr.isArray()) {
                        continue;
                    }
                    for (JsonNode pat : pArr) {
                        String id = pat.path("id").asText("").trim();
                        if (id.isBlank()) {
                            continue;
                        }
                        String slotKey = pat.path("slot_key").asText("").trim();
                        String patName = pat.path("name").asText("").trim();
                        String defectClass = pat.path("defect_class").asText("").trim();
                        String defectId = extractDefectId(defectClass);
                        String axesRaw = pat.path("axes").asText("");
                        Set<String> axes = new LinkedHashSet<>();
                        for (String ax : axesRaw.split("[,;\\s]+")) {
                            String norm = ax.trim().toLowerCase(Locale.ROOT);
                            if (!norm.isBlank()) {
                                axes.add(norm);
                            }
                        }
                        String rawAgentRule = pat.path("agent_rule").asText("").trim();
                        String[] splitRule = splitRuleAndProof(rawAgentRule);
                        String defectPrevented = pat.path("defect_prevented").asText("").trim();
                        String searchable = (id + " " + slotKey + " " + patName + " " + nameRu + " " + principle
                                + " " + focus + " " + axesRaw + " " + defectClass + " " + defectPrevented + " " + splitRule[0])
                                .toLowerCase(Locale.ROOT);

                        loadedPatterns.add(new IndexedPattern(
                                id, slotKey, patName, nameRu, tag, tagPrefix,
                                defectId, defectClass, Set.copyOf(axes),
                                splitRule[0], splitRule[1], searchable
                        ));
                    }
                }
            }

            this.patterns = List.copyOf(loadedPatterns);
            this.commonPracticesById = Map.copyOf(loadedCommon);
            this.totalPhilosophers = philCount;
            this.totalConflictRules = cpfCount;
            this.loadedFromPath = indexPath;
            this.indexLoaded = !this.patterns.isEmpty();
            this.initialized = true;
            log.info("BarcanMarcusPatternEngine loaded {} philosophers, {} personal patterns, {} ACP, {} CPF from {}",
                    philCount, this.patterns.size(), this.commonPracticesById.size(), cpfCount, indexPath);
        } catch (Exception e) {
            log.warn("BarcanMarcusPatternEngine failed to load {}: {}", indexPath, e.getMessage());
            this.initialized = true;
        }
    }

    public boolean isIndexLoaded() {
        ensureLoaded();
        return indexLoaded;
    }

    public int getTotalPhilosophers() {
        ensureLoaded();
        return totalPhilosophers;
    }

    public int getTotalCorpusEntries() {
        ensureLoaded();
        return patterns.size() + commonPracticesById.size() + totalConflictRules;
    }

    public Path getLoadedFromPath() {
        ensureLoaded();
        return loadedFromPath;
    }

    /**
     * Zero-LLM-token lookup of the most relevant Barcan Marcus philosopher patterns and proof obligations.
     */
    public BarcanGuardrailBundle lookup(String roleTag, String queryText, int maxPatterns) {
        ensureLoaded();
        long startNs = System.nanoTime();
        int limit = Math.max(1, Math.min(maxPatterns, 6));
        String normalizedRoleTag = extractTagPrefix(roleTag);
        String text = queryText == null ? "" : queryText;
        String lowerText = text.toLowerCase(Locale.ROOT);

        Set<String> targetAxes = new LinkedHashSet<>();
        Set<String> targetDefects = new LinkedHashSet<>();
        Set<String> targetTags = new LinkedHashSet<>();
        if (!normalizedRoleTag.isBlank()) {
            targetTags.add(normalizedRoleTag);
        }

        Matcher dm = EXPLICIT_DEFECT_RE.matcher(text);
        while (dm.find()) {
            targetDefects.add(dm.group(1).toUpperCase(Locale.ROOT));
        }
        Matcher tm = EXPLICIT_TAG_RE.matcher(text);
        while (tm.find()) {
            targetTags.add(tm.group(1).toUpperCase(Locale.ROOT));
        }

        for (OntologyRule rule : RU_EN_ONTOLOGY) {
            boolean matched = false;
            for (String stem : rule.stems()) {
                if (lowerText.contains(stem)) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                targetAxes.addAll(rule.axes());
                targetDefects.addAll(rule.defects());
                targetTags.addAll(rule.tags());
            }
        }

        // Tokenize query for direct lexical match (skipping short stopwords)
        Set<String> queryTokens = new LinkedHashSet<>();
        Matcher wm = WORD_SPLIT_RE.matcher(lowerText);
        while (wm.find()) {
            String tok = wm.group();
            if (tok.length() >= 4 && !STOPWORDS.contains(tok)) {
                queryTokens.add(tok);
            }
        }

        List<SelectedPattern> scored = new ArrayList<>();
        for (IndexedPattern p : patterns) {
            double score = 0.0;
            if (!normalizedRoleTag.isBlank() && normalizedRoleTag.equals(p.barcanTagPrefix())) {
                score += 6.0;
            } else if (targetTags.contains(p.barcanTagPrefix())) {
                score += 3.0;
            }
            if (!p.defectId().isBlank() && targetDefects.contains(p.defectId())) {
                score += 5.0;
            }
            for (String ax : targetAxes) {
                if (p.axes().contains(ax)) {
                    score += 2.2;
                }
            }
            int tokenHits = 0;
            for (String tok : queryTokens) {
                if (p.searchableText().contains(tok)) {
                    tokenHits++;
                    if (tokenHits >= 4) {
                        break;
                    }
                }
            }
            score += tokenHits * 1.4;

            if (score > 0.0) {
                scored.add(new SelectedPattern(
                        p.patternId(),
                        p.philosopherNameRu(),
                        p.barcanTagPrefix(),
                        p.defectId().isBlank() ? "D001" : p.defectId(),
                        p.rule(),
                        p.proofObligation(),
                        score
                ));
            }
        }

        scored.sort(Comparator.comparingDouble(SelectedPattern::score).reversed()
                .thenComparing(SelectedPattern::patternId));

        // Deduplicate by philosopher + slot_key so each guardrail brings a distinct epistemic angle
        List<SelectedPattern> top = new ArrayList<>(limit);
        Set<String> seenPhilosophers = new HashSet<>();
        for (SelectedPattern cand : scored) {
            if (seenPhilosophers.add(cand.philosopherNameRu())) {
                top.add(cand);
                if (top.size() >= limit) {
                    break;
                }
            }
        }

        List<CommonPractice> selectedCommon = new ArrayList<>();
        Set<String> seenAcp = new LinkedHashSet<>();
        for (String defect : targetDefects) {
            for (String acpId : DEFECT_TO_ACP.getOrDefault(defect, List.of())) {
                if (seenAcp.add(acpId) && commonPracticesById.containsKey(acpId)) {
                    selectedCommon.add(commonPracticesById.get(acpId));
                    if (selectedCommon.size() >= 2) {
                        break;
                    }
                }
            }
            if (selectedCommon.size() >= 2) {
                break;
            }
        }
        if (selectedCommon.isEmpty() && commonPracticesById.containsKey("ACP-001")) {
            selectedCommon.add(commonPracticesById.get("ACP-001"));
        }

        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        return new BarcanGuardrailBundle(
                indexLoaded,
                totalPhilosophers,
                patterns.size(),
                commonPracticesById.size(),
                totalConflictRules,
                elapsedMs,
                List.copyOf(targetDefects),
                List.copyOf(top),
                List.copyOf(selectedCommon)
        );
    }

    private static String extractTagPrefix(String rawTag) {
        if (rawTag == null || rawTag.isBlank()) {
            return "";
        }
        Matcher m = EXPLICIT_TAG_RE.matcher(rawTag);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : "";
    }

    private static String extractDefectId(String defectClass) {
        if (defectClass == null || defectClass.isBlank()) {
            return "";
        }
        Matcher m = EXPLICIT_DEFECT_RE.matcher(defectClass);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : "";
    }

    private static String[] splitRuleAndProof(String raw) {
        if (raw == null || raw.isBlank()) {
            return new String[]{"", ""};
        }
        // Strip boilerplate trailing disclaimer
        int applyIdx = raw.indexOf(" Apply it only as a ");
        String trimmed = applyIdx > 0 ? raw.substring(0, applyIdx).trim() : raw.trim();
        int proofIdx = trimmed.indexOf("Proof obligation:");
        if (proofIdx >= 0) {
            String rulePart = trimmed.substring(0, proofIdx).trim();
            String proofPart = trimmed.substring(proofIdx + "Proof obligation:".length()).trim();
            return new String[]{rulePart, proofPart};
        }
        return new String[]{trimmed, ""};
    }
}
