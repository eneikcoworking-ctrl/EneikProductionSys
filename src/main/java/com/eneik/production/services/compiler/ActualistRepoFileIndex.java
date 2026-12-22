package com.eneik.production.services.compiler;

import java.io.File;
import java.util.*;
import java.util.function.Predicate;

/**
 * Zero-LLM-token actualist repository file indexer (Ruth Barcan Marcus, BARCAN-TAG-01_ACTUALIST-OBJECT).
 *
 * Replaces the legacy English-only {@code getFeatureName -> NewFeatureService.java} heuristic:
 * 1. Indexes real files in the project workspace or bare git mirror (never ambient factory CWD).
 * 2. Maps both Russian and English engineering stems to real file paths in the repository.
 * 3. When a real repository already has files for a role, returns real existing anchor paths instead
 *    of fabricating non-existent {@code NewFeatureService.java} paths.
 * 4. For genuinely empty greenfield repos only, derives a clean, domain-neutral CamelCase identifier
 *    using deterministic Cyrillic-to-Latin transliteration — never {@code NewFeature}, {@code Chess}, or {@code Board}.
 */
public final class ActualistRepoFileIndex {

    private static final int MAX_ANCHOR_FILES = 5;

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", ".next", ".venv", "__pycache__", ".eneik", ".idea"
    );

    private static final Set<String> STOP_WORDS = Set.of(
            "with", "from", "that", "this", "have", "will", "should", "must", "into", "when", "then",
            "given", "need", "make", "create", "build", "update", "implement", "feature", "task",
            "recommendation", "based", "completion", "kano", "refactoring", "description", "required",
            "cleanup", "рекомендация", "сделать", "добавить", "создать", "обновить", "нужно", "надо",
            "чтобы", "который", "которая", "которые", "через", "после", "перед", "для", "этого"
    );

    /**
     * Bilingual RU stem -> EN repository path tokens for deterministic zero-token matching.
     */
    private static final Map<String, List<String>> RU_TO_EN_PATH_TOKENS = Map.ofEntries(
            Map.entry("дашборд", List.of("dashboard", "panel", "overview", "metrics")),
            Map.entry("панел", List.of("dashboard", "panel", "console")),
            Map.entry("метрик", List.of("metric", "analytics", "stats", "telemetry", "kpi")),
            Map.entry("аналит", List.of("analytics", "metric", "report", "chart")),
            Map.entry("отчет", List.of("report", "export", "summary")),
            Map.entry("отчёт", List.of("report", "export", "summary")),
            Map.entry("автор", List.of("auth", "login", "security", "jwt", "session")),
            Map.entry("вход", List.of("login", "auth", "signin")),
            Map.entry("пользовател", List.of("user", "account", "profile", "member")),
            Map.entry("профил", List.of("profile", "account", "user")),
            Map.entry("заказ", List.of("order", "checkout", "cart")),
            Map.entry("корзин", List.of("cart", "basket", "checkout")),
            Map.entry("оплат", List.of("payment", "billing", "invoice", "checkout")),
            Map.entry("платеж", List.of("payment", "billing", "transaction")),
            Map.entry("платёж", List.of("payment", "billing", "transaction")),
            Map.entry("поиск", List.of("search", "query", "index", "filter")),
            Map.entry("фильтр", List.of("filter", "search", "query")),
            Map.entry("уведомл", List.of("notification", "alert", "notify", "mail")),
            Map.entry("экспорт", List.of("export", "download", "csv", "pdf", "report")),
            Map.entry("импорт", List.of("import", "upload", "parser")),
            Map.entry("кэш", List.of("cache", "redis", "store")),
            Map.entry("миграц", List.of("migration", "flyway", "schema", "sql")),
            Map.entry("схем", List.of("schema", "migration", "model", "entity")),
            Map.entry("баз", List.of("repository", "entity", "migration", "database", "store")),
            Map.entry("таблиц", List.of("table", "grid", "list", "entity", "migration")),
            Map.entry("контроллер", List.of("controller", "api", "endpoint", "route", "handler")),
            Map.entry("эндпоинт", List.of("controller", "api", "endpoint", "route")),
            Map.entry("настройк", List.of("settings", "config", "preferences")),
            Map.entry("конфиг", List.of("config", "settings", "properties")),
            Map.entry("документ", List.of("document", "doc", "file", "knowledge")),
            Map.entry("чат", List.of("chat", "message", "conversation", "assistant")),
            Map.entry("сообщен", List.of("message", "chat", "notification")),
            Map.entry("тест", List.of("test", "spec", "e2e", "verify")),
            Map.entry("график", List.of("chart", "graph", "plot", "analytics")),
            Map.entry("статус", List.of("status", "health", "state", "monitor")),
            Map.entry("мониторинг", List.of("monitor", "health", "telemetry", "status")),
            Map.entry("очеред", List.of("queue", "worker", "job", "dispatch")),
            Map.entry("расписан", List.of("schedule", "calendar", "cron", "booking")),
            Map.entry("бронир", List.of("booking", "reservation", "schedule")),
            Map.entry("роли", List.of("role", "permission", "rbac", "auth")),
            Map.entry("безопасн", List.of("security", "auth", "guard", "policy")),
            Map.entry("доск", List.of("board", "kanban", "dashboard", "panel")),
            Map.entry("карточк", List.of("card", "item", "widget", "panel"))
    );

    private static final Map<Character, String> CYRILLIC_TO_LATIN = Map.ofEntries(
            Map.entry('а', "a"), Map.entry('б', "b"), Map.entry('в', "v"), Map.entry('г', "g"),
            Map.entry('д', "d"), Map.entry('е', "e"), Map.entry('ё', "e"), Map.entry('ж', "zh"),
            Map.entry('з', "z"), Map.entry('и', "i"), Map.entry('й', "y"), Map.entry('к', "k"),
            Map.entry('л', "l"), Map.entry('м', "m"), Map.entry('н', "n"), Map.entry('о', "o"),
            Map.entry('п', "p"), Map.entry('р', "r"), Map.entry('с', "s"), Map.entry('т', "t"),
            Map.entry('у', "u"), Map.entry('ф', "f"), Map.entry('х', "kh"), Map.entry('ц', "ts"),
            Map.entry('ч', "ch"), Map.entry('ш', "sh"), Map.entry('щ', "shch"), Map.entry('ъ', ""),
            Map.entry('ы', "y"), Map.entry('ь', ""), Map.entry('э', "e"), Map.entry('ю', "yu"),
            Map.entry('я', "ya")
    );

    private ActualistRepoFileIndex() {}

    /**
     * Collect all relative file paths in a physical workspace directory (ignoring VCS/build caches).
     */
    public static List<String> indexWorkspaceFiles(File workspaceDir) {
        if (workspaceDir == null || !workspaceDir.isDirectory()) {
            return List.of();
        }
        List<String> files = new ArrayList<>();
        collectRecursive(workspaceDir, workspaceDir, files);
        Collections.sort(files);
        return files;
    }

    private static void collectRecursive(File root, File current, List<String> out) {
        File[] children = current.listFiles();
        if (children == null) {
            return;
        }
        for (File f : children) {
            String name = f.getName();
            if (f.isDirectory()) {
                if (!IGNORED_DIRS.contains(name)) {
                    collectRecursive(root, f, out);
                }
            } else {
                String rel = root.toPath().relativize(f.toPath()).toString().replace('\\', '/');
                out.add(rel);
            }
        }
    }

    /**
     * Extract bilingual (EN + RU-mapped) search tokens from the operator's brief/wishlist.
     */
    public static Set<String> extractBilingualKeywords(String text) {
        if (text == null || text.isBlank()) {
            return Set.of();
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Set<String> keywords = new LinkedHashSet<>();

        for (Map.Entry<String, List<String>> entry : RU_TO_EN_PATH_TOKENS.entrySet()) {
            if (lower.contains(entry.getKey())) {
                keywords.addAll(entry.getValue());
            }
        }

        String[] words = lower.split("[^a-zA-Z0-9а-яА-ЯёЁ]+");
        for (String w : words) {
            if (w.length() >= 4 && !STOP_WORDS.contains(w)) {
                keywords.add(w);
                if (containsCyrillic(w)) {
                    String translit = transliterate(w);
                    if (translit.length() >= 4) {
                        keywords.add(translit);
                    }
                }
            }
        }
        return keywords;
    }

    /**
     * Match real repository files by bilingual keywords + role relevance.
     * If no keyword matches directly, returns up to {@code MAX_ANCHOR_FILES} real role-relevant
     * anchor files from the repository so the worker is grounded in actual existing paths instead
     * of a fabricated {@code NewFeatureService.java}.
     */
    public static List<String> selectActualFilesForRole(List<String> allRepoFiles,
                                                        Set<String> keywords,
                                                        Predicate<String> roleFilter) {
        if (allRepoFiles == null || allRepoFiles.isEmpty()) {
            return List.of();
        }
        List<String> roleEligible = new ArrayList<>();
        for (String rel : allRepoFiles) {
            if (rel != null && !rel.isBlank() && roleFilter.test(rel)) {
                roleEligible.add(rel);
            }
        }
        if (roleEligible.isEmpty()) {
            return List.of();
        }

        // Score by full relative path match (filename match gets double weight)
        record ScoredPath(String path, int score) {}
        List<ScoredPath> matched = new ArrayList<>();
        for (String rel : roleEligible) {
            String lowerRel = rel.toLowerCase(Locale.ROOT);
            int slash = lowerRel.lastIndexOf('/');
            String lowerName = slash >= 0 ? lowerRel.substring(slash + 1) : lowerRel;
            int score = 0;
            for (String kw : keywords) {
                if (kw == null || kw.length() < 3) {
                    continue;
                }
                if (lowerName.contains(kw)) {
                    score += 3;
                } else if (lowerRel.contains(kw)) {
                    score += 1;
                }
            }
            if (score > 0) {
                matched.add(new ScoredPath(rel, score));
            }
        }

        if (!matched.isEmpty()) {
            matched.sort(Comparator.comparingInt(ScoredPath::score).reversed().thenComparing(ScoredPath::path));
            List<String> result = new ArrayList<>();
            for (ScoredPath sp : matched) {
                result.add(sp.path());
                if (result.size() >= MAX_ANCHOR_FILES * 2) {
                    break;
                }
            }
            return result;
        }

        // Actualist fallback: return real existing anchor files for this role in the repo (never NewFeatureService)
        return roleEligible.stream()
                .sorted(Comparator.comparingInt(ActualistRepoFileIndex::anchorPriority).thenComparing(p -> p))
                .limit(MAX_ANCHOR_FILES)
                .toList();
    }

    private static int anchorPriority(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("controller") || lower.contains("service") || lower.contains("route")
                || lower.contains("app.") || lower.contains("index.") || lower.contains("main.")) {
            return 0;
        }
        if (lower.contains("model") || lower.contains("entity") || lower.contains("schema") || lower.contains("migration")) {
            return 1;
        }
        return 2;
    }

    /**
     * Derive a clean, domain-neutral CamelCase feature identifier for genuinely empty greenfield repos.
     * Supports Russian briefs via bilingual stem mapping and deterministic Cyrillic transliteration.
     * Never hardcodes "Chess" or "Board" and avoids generic "NewFeature" whenever meaningful terms exist.
     */
    public static String deriveNeutralFeatureIdentifier(String wishContent) {
        if (wishContent == null || wishContent.isBlank()) {
            return "Capability";
        }
        String lower = wishContent.toLowerCase(Locale.ROOT);

        // 1. Prefer explicit English domain word (skipping stopwords)
        for (String w : lower.split("[^a-zA-Z0-9]+")) {
            if (w.length() >= 4 && !STOP_WORDS.contains(w) && Character.isLetter(w.charAt(0))) {
                return capitalize(w);
            }
        }

        // 2. Map well-known Russian engineering stem to clean English identifier
        for (Map.Entry<String, List<String>> entry : RU_TO_EN_PATH_TOKENS.entrySet()) {
            if (lower.contains(entry.getKey()) && !entry.getValue().isEmpty()) {
                return capitalize(entry.getValue().get(0));
            }
        }

        // 3. Deterministic Cyrillic-to-Latin transliteration of the first meaningful Russian term
        for (String w : lower.split("[^а-яА-ЯёЁ]+")) {
            if (w.length() >= 4 && !STOP_WORDS.contains(w)) {
                String translit = transliterate(w);
                if (translit.length() >= 3) {
                    return capitalize(translit);
                }
            }
        }

        return "Capability";
    }

    public static String transliterate(String cyrillic) {
        if (cyrillic == null || cyrillic.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (char ch : cyrillic.toLowerCase(Locale.ROOT).toCharArray()) {
            String mapped = CYRILLIC_TO_LATIN.get(ch);
            if (mapped != null) {
                sb.append(mapped);
            } else if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static boolean containsCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeBlock.of(s.charAt(i)) == Character.UnicodeBlock.CYRILLIC) {
                return true;
            }
        }
        return false;
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) {
            return "Capability";
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
