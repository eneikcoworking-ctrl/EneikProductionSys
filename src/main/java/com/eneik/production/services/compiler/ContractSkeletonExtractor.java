package com.eneik.production.services.compiler;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-LLM-token 1-hop Contract Skeleton Extractor & Semantic Conflict Lock
 * (Pass 6.1 — inspired by LARGER / CodeNib, arXiv mid-2026).
 *
 * <p>Epistemic grounding:
 * <ul>
 *   <li>{@code DONALD_DEVIDSON_01_HOLISM_IMPACT_MAP}: compute 1-hop import/symbol neighborhood
 *       around a task's declared files so workers see real neighbor DTOs/signatures/routes/tables
 *       without bloating prompts or triggering {@code SCOPE_INSUFFICIENT}.</li>
 *   <li>{@code SOL_KRIPKE_01_RIGID_API_REFERENT}: prevent concurrent WIP slots from editing
 *       overlapping 1-hop contract graphs ({@link #detectSemanticConflict}).</li>
 *   <li>In-memory LRU cache keyed by {@code (repoKey, HEAD SHA)} bounded strictly to {@code <= 16 MB}
 *       so Hetzner RAM stays flat with zero external graph DB or LSP daemons.</li>
 * </ul>
 */
public final class ContractSkeletonExtractor {

    public static final long MAX_CACHE_BYTES = 16L * 1024L * 1024L;
    public static final int MAX_SKELETON_CHARS = 6000;
    public static final int MAX_NEIGHBOR_FILES = 12;
    private static final int MAX_FILE_READ_BYTES = 128 * 1024;
    private static final int MAX_INDEXED_SOURCE_FILES = 400;
    private static final int MAX_SIGNATURES_PER_FILE = 18;

    private static final Pattern JAVA_PACKAGE = Pattern.compile("^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;");
    private static final Pattern JAVA_IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?([a-zA-Z0-9_.*]+)\\s*;");
    private static final Pattern JAVA_TYPE = Pattern.compile(
            "^\\s*(?:public|protected)?\\s*(?:abstract\\s+|final\\s+|sealed\\s+|static\\s+)*"
                    + "(class|interface|record|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)([^\\{;]*)");
    private static final Pattern JAVA_METHOD = Pattern.compile(
            "^\\s*(?:public|protected)\\s+(?:static\\s+|final\\s+|synchronized\\s+|default\\s+)*"
                    + "(?:<[^>]+>\\s+)?([A-Za-z_][A-Za-z0-9_<>,.?\\[\\]\\s]*?)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)");
    private static final Pattern JAVA_ROUTE = Pattern.compile(
            "@(RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)\\s*(?:\\(([^)]*)\\))?");
    private static final Pattern JAVA_TABLE = Pattern.compile("@Table\\s*\\([^)]*name\\s*=\\s*\"([^\"]+)\"");

    private static final Pattern PY_FROM_IMPORT = Pattern.compile("^\\s*from\\s+([a-zA-Z0-9_.]+)\\s+import\\s+(.+)");
    private static final Pattern PY_IMPORT = Pattern.compile("^\\s*import\\s+([a-zA-Z0-9_.,\\s]+)");
    private static final Pattern PY_CLASS = Pattern.compile("^\\s*class\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(\\([^)]*\\))?\\s*:");
    private static final Pattern PY_DEF = Pattern.compile("^\\s*(async\\s+)?def\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*\\(([^)]*)\\)(?:\\s*->\\s*([^:]+))?\\s*:");
    private static final Pattern PY_ROUTE = Pattern.compile("^\\s*@([A-Za-z0-9_]+\\.(?:route|get|post|put|delete|patch)\\s*\\([^)]*\\))");

    private static final Pattern TS_IMPORT = Pattern.compile("import\\s+(?:[^;\"']+\\s+from\\s+)?[\"']([^\"']+)[\"']");
    private static final Pattern TS_EXPORT = Pattern.compile(
            "^\\s*export\\s+(?:default\\s+)?(?:declare\\s+)?(?:async\\s+)?"
                    + "(function|class|interface|type|enum|const)\\s+([A-Za-z_$][A-Za-z0-9_$]*)([^\\{;]*)");
    private static final Pattern TS_ROUTE = Pattern.compile(
            "(?:app|router)\\.(get|post|put|delete|patch)\\s*\\(\\s*[\"']([^\"']+)[\"']");

    private static final Pattern SQL_CREATE_TABLE = Pattern.compile(
            "(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?[\"`]?([a-zA-Z0-9_.]+)[\"`]?");
    private static final Pattern SQL_ALTER_TABLE = Pattern.compile(
            "(?i)ALTER\\s+TABLE\\s+[\"`]?([a-zA-Z0-9_.]+)[\"`]?");

    public record FileContract(
            String path,
            String language,
            String packageName,
            Set<String> declaredSymbols,
            Set<String> imports,
            List<String> signatures,
            List<String> routes,
            List<String> tables
    ) {
        public long estimatedBytes() {
            long bytes = 96L + strBytes(path) + strBytes(language) + strBytes(packageName);
            for (String s : declaredSymbols) bytes += strBytes(s) + 16L;
            for (String s : imports) bytes += strBytes(s) + 16L;
            for (String s : signatures) bytes += strBytes(s) + 16L;
            for (String s : routes) bytes += strBytes(s) + 16L;
            for (String s : tables) bytes += strBytes(s) + 16L;
            return bytes;
        }
    }

    public record RepoContractGraph(
            String repoKey,
            String headSha,
            Map<String, FileContract> files,
            Map<String, Set<String>> forwardDeps,
            Map<String, Set<String>> reverseDeps,
            long estimatedBytes
    ) {}

    public record OneHopContractResult(
            String headSha,
            boolean cacheHit,
            List<String> seedFiles,
            List<String> neighborFiles,
            Set<String> contractClosure,
            String skeletonBlock
    ) {}

    public record SemanticConflict(
            UUID conflictingTaskId,
            List<String> overlappingPaths,
            boolean directFileOverlap
    ) {}

    private static final LinkedHashMap<String, RepoContractGraph> GRAPH_CACHE =
            new LinkedHashMap<>(32, 0.75f, true);
    private static long currentCacheBytes = 0L;

    private ContractSkeletonExtractor() {}

    public static synchronized long getCacheBytes() {
        return currentCacheBytes;
    }

    public static synchronized int getCacheEntries() {
        return GRAPH_CACHE.size();
    }

    public static synchronized void clearCache() {
        GRAPH_CACHE.clear();
        currentCacheBytes = 0L;
    }

    /**
     * Builds (or retrieves from the <=16 MB HEAD-SHA LRU cache) the 1-hop contract graph for a workspace directory.
     */
    public static OneHopContractResult extractForWorkspace(
            Path workspaceDir,
            Collection<String> seedFiles,
            Collection<String> alreadyLoadedFiles) {
        if (workspaceDir == null || !Files.isDirectory(workspaceDir)) {
            return emptyResult(seedFiles);
        }
        String repoKey = "ws:" + workspaceDir.toAbsolutePath().normalize();
        String headSha = resolveGitHeadSha(workspaceDir.toFile(), false);
        boolean[] cacheHit = new boolean[1];
        RepoContractGraph graph = getOrBuildGraph(repoKey, headSha, cacheHit, () -> buildGraphFromWorkspace(repoKey, headSha, workspaceDir));
        return resolveOneHop(graph, cacheHit[0], seedFiles, alreadyLoadedFiles);
    }

    /**
     * Builds (or retrieves from cache) the 1-hop contract graph from a bare git mirror (`/var/lib/eneik/mirrors/<name>.git`).
     */
    public static OneHopContractResult extractForBareMirror(
            File bareMirrorDir,
            Collection<String> seedFiles,
            Collection<String> alreadyLoadedFiles) {
        if (bareMirrorDir == null || !bareMirrorDir.isDirectory()) {
            return emptyResult(seedFiles);
        }
        String repoKey = "mirror:" + bareMirrorDir.toPath().toAbsolutePath().normalize();
        String headSha = resolveGitHeadSha(bareMirrorDir, true);
        if (headSha == null || headSha.isBlank()) {
            return emptyResult(seedFiles);
        }
        boolean[] cacheHit = new boolean[1];
        RepoContractGraph graph = getOrBuildGraph(repoKey, headSha, cacheHit, () -> buildGraphFromBareMirror(repoKey, headSha, bareMirrorDir));
        return resolveOneHop(graph, cacheHit[0], seedFiles, alreadyLoadedFiles);
    }

    /**
     * Direct graph lookup (cached by HEAD SHA) for Semantic Conflict Lock checks in ProjectFlowService.
     */
    public static RepoContractGraph loadGraphForProject(File workspaceDir, File bareMirrorDir) {
        if (workspaceDir != null && workspaceDir.isDirectory()) {
            String repoKey = "ws:" + workspaceDir.toPath().toAbsolutePath().normalize();
            String headSha = resolveGitHeadSha(workspaceDir, false);
            return getOrBuildGraph(repoKey, headSha, new boolean[1], () -> buildGraphFromWorkspace(repoKey, headSha, workspaceDir.toPath()));
        }
        if (bareMirrorDir != null && bareMirrorDir.isDirectory()) {
            String repoKey = "mirror:" + bareMirrorDir.toPath().toAbsolutePath().normalize();
            String headSha = resolveGitHeadSha(bareMirrorDir, true);
            if (headSha != null && !headSha.isBlank()) {
                return getOrBuildGraph(repoKey, headSha, new boolean[1], () -> buildGraphFromBareMirror(repoKey, headSha, bareMirrorDir));
            }
        }
        return null;
    }

    /**
     * Pure helper for unit tests and in-memory repos: builds a contract graph directly from a map of relativePath -> source text.
     */
    public static RepoContractGraph buildGraphFromMap(String repoKey, String headSha, Map<String, String> fileContents) {
        Map<String, FileContract> contracts = new LinkedHashMap<>();
        if (fileContents != null) {
            List<String> sortedPaths = new ArrayList<>(fileContents.keySet());
            Collections.sort(sortedPaths);
            int count = 0;
            for (String rawPath : sortedPaths) {
                if (count >= MAX_INDEXED_SOURCE_FILES) {
                    break;
                }
                String rel = normalizeRelPath(rawPath);
                if (!isSupportedSourceFile(rel)) {
                    continue;
                }
                String content = fileContents.get(rawPath);
                if (content == null) {
                    continue;
                }
                contracts.put(rel, parseFileContract(rel, content));
                count++;
            }
        }
        return linkDependencies(repoKey != null ? repoKey : "mem", headSha != null ? headSha : "HEAD", contracts);
    }

    /**
     * Semantic Conflict Lock (DONALD_DEVIDSON_01_HOLISM_IMPACT_MAP + SOL_KRIPKE_01_RIGID_API_REFERENT):
     * Refuses concurrent WIP dispatch if a candidate task's 1-hop contract closure intersects any active task's 1-hop closure.
     */
    public static Optional<SemanticConflict> detectSemanticConflict(
            RepoContractGraph graph,
            Collection<String> candidateScope,
            Map<UUID, Collection<String>> activeTaskScopes) {
        Set<String> candSeeds = normalizePaths(candidateScope);
        if (candSeeds.isEmpty() || activeTaskScopes == null || activeTaskScopes.isEmpty()) {
            return Optional.empty();
        }
        Set<String> candClosure = computeContractClosure(graph, candSeeds);

        for (Map.Entry<UUID, Collection<String>> entry : activeTaskScopes.entrySet()) {
            UUID activeId = entry.getKey();
            Set<String> activeSeeds = normalizePaths(entry.getValue());
            if (activeSeeds.isEmpty()) {
                continue;
            }
            Set<String> activeClosure = computeContractClosure(graph, activeSeeds);

            List<String> overlap = new ArrayList<>();
            boolean direct = false;
            for (String p : candClosure) {
                if (activeClosure.contains(p)) {
                    overlap.add(p);
                    if (candSeeds.contains(p) && activeSeeds.contains(p)) {
                        direct = true;
                    }
                }
            }
            if (!overlap.isEmpty()) {
                Collections.sort(overlap);
                return Optional.of(new SemanticConflict(activeId, List.copyOf(overlap), direct));
            }
        }
        return Optional.empty();
    }

    /**
     * Computes {@code seeds U 1-hop-forward(seeds) U 1-hop-reverse(seeds)} within the contract graph.
     */
    public static Set<String> computeContractClosure(RepoContractGraph graph, Collection<String> seedFiles) {
        Set<String> closure = new LinkedHashSet<>(normalizePaths(seedFiles));
        if (graph == null || closure.isEmpty()) {
            return closure;
        }
        List<String> seeds = new ArrayList<>(closure);
        for (String seed : seeds) {
            Set<String> fwd = graph.forwardDeps().get(seed);
            if (fwd != null) {
                closure.addAll(fwd);
            }
            Set<String> rev = graph.reverseDeps().get(seed);
            if (rev != null) {
                closure.addAll(rev);
            }
        }
        return closure;
    }

    /**
     * Resolves 1-hop neighbors and formats the compact contract skeleton block (0 tokens).
     */
    public static OneHopContractResult resolveOneHop(
            RepoContractGraph graph,
            boolean cacheHit,
            Collection<String> seedFiles,
            Collection<String> alreadyLoadedFiles) {
        Set<String> normalizedSeeds = normalizePaths(seedFiles);
        Set<String> loaded = normalizePaths(alreadyLoadedFiles);
        if (graph == null || normalizedSeeds.isEmpty()) {
            return new OneHopContractResult(
                    graph != null ? graph.headSha() : "",
                    cacheHit,
                    List.copyOf(normalizedSeeds),
                    List.of(),
                    normalizedSeeds,
                    ""
            );
        }

        Set<String> closure = computeContractClosure(graph, normalizedSeeds);
        List<String> neighbors = new ArrayList<>();
        for (String path : closure) {
            if (!normalizedSeeds.contains(path)) {
                neighbors.add(path);
            }
        }
        Collections.sort(neighbors);

        // Render compact contract skeleton for neighbors NOT already loaded in full
        List<String> skeletonTargets = new ArrayList<>();
        for (String n : neighbors) {
            if (!loaded.contains(n) && graph.files().containsKey(n)) {
                skeletonTargets.add(n);
            }
            if (skeletonTargets.size() >= MAX_NEIGHBOR_FILES) {
                break;
            }
        }

        String block = formatSkeletonBlock(graph, normalizedSeeds, skeletonTargets);
        return new OneHopContractResult(
                graph.headSha(),
                cacheHit,
                List.copyOf(normalizedSeeds),
                List.copyOf(neighbors),
                Collections.unmodifiableSet(closure),
                block
        );
    }

    private static String formatSkeletonBlock(RepoContractGraph graph, Set<String> seeds, List<String> skeletonTargets) {
        if (skeletonTargets.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String shortSha = graph.headSha() != null && graph.headSha().length() > 12
                ? graph.headSha().substring(0, 12)
                : (graph.headSha() != null ? graph.headSha() : "HEAD");
        sb.append("### 1-HOP CONTRACT SKELETON (LARGER/CodeNib, 0-tok, HEAD=").append(shortSha).append(")\n");
        sb.append("Use these verified neighbor signatures, routes, and schemas directly; do NOT guess types or request SCOPE_INSUFFICIENT for read-only contracts:\n");

        for (String target : skeletonTargets) {
            FileContract fc = graph.files().get(target);
            if (fc == null) {
                continue;
            }
            StringBuilder entry = new StringBuilder();
            entry.append("\n- `").append(fc.path()).append("` [").append(fc.language()).append("]");
            if (fc.packageName() != null && !fc.packageName().isBlank()) {
                entry.append(" pkg=").append(fc.packageName());
            }
            entry.append("\n");
            if (!fc.tables().isEmpty()) {
                entry.append("  tables: ").append(String.join(", ", fc.tables())).append("\n");
            }
            if (!fc.routes().isEmpty()) {
                entry.append("  routes: ").append(String.join(" | ", fc.routes())).append("\n");
            }
            if (!fc.signatures().isEmpty()) {
                for (String sig : fc.signatures()) {
                    entry.append("  ").append(sig).append("\n");
                }
            }
            if (sb.length() + entry.length() > MAX_SKELETON_CHARS) {
                sb.append("\n... [skeleton capped at ").append(MAX_SKELETON_CHARS).append(" chars]\n");
                break;
            }
            sb.append(entry);
        }
        return sb.toString().stripTrailing();
    }

    static FileContract parseFileContract(String relPath, String content) {
        String lower = relPath.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".java")) {
            return parseJava(relPath, content);
        }
        if (lower.endsWith(".py")) {
            return parsePython(relPath, content);
        }
        if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".js")
                || lower.endsWith(".jsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")
                || lower.endsWith(".svelte")) {
            return parseTsJs(relPath, content);
        }
        if (lower.endsWith(".sql")) {
            return parseSql(relPath, content);
        }
        return new FileContract(relPath, "other", "", Set.of(), Set.of(), List.of(), List.of(), List.of());
    }

    private static FileContract parseJava(String relPath, String content) {
        String pkg = "";
        Set<String> symbols = new LinkedHashSet<>();
        Set<String> imports = new LinkedHashSet<>();
        List<String> signatures = new ArrayList<>();
        List<String> routes = new ArrayList<>();
        List<String> tables = new ArrayList<>();

        for (String rawLine : content.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("*")) {
                continue;
            }
            Matcher pm = JAVA_PACKAGE.matcher(line);
            if (pm.find()) {
                pkg = pm.group(1);
                continue;
            }
            Matcher im = JAVA_IMPORT.matcher(line);
            if (im.find()) {
                imports.add(im.group(1));
                continue;
            }
            Matcher rm = JAVA_ROUTE.matcher(line);
            if (rm.find()) {
                String ann = "@" + rm.group(1) + (rm.group(2) != null ? "(" + rm.group(2).trim() + ")" : "");
                if (routes.size() < 12) routes.add(ann);
                continue;
            }
            Matcher tm = JAVA_TABLE.matcher(line);
            if (tm.find()) {
                tables.add(tm.group(1));
                continue;
            }
            Matcher typ = JAVA_TYPE.matcher(line);
            if (typ.find()) {
                String kind = typ.group(1);
                String name = typ.group(2);
                String tail = typ.group(3) != null ? typ.group(3).trim() : "";
                symbols.add(name);
                if (!pkg.isEmpty()) {
                    symbols.add(pkg + "." + name);
                }
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    String header = kind + " " + name + (tail.isEmpty() ? "" : " " + truncate(tail, 80));
                    signatures.add(header.trim());
                }
                continue;
            }
            if (signatures.size() < MAX_SIGNATURES_PER_FILE && !line.contains(" class ") && !line.contains(" interface ")) {
                Matcher mm = JAVA_METHOD.matcher(line);
                if (mm.find()) {
                    String ret = mm.group(1).trim();
                    String name = mm.group(2).trim();
                    String params = truncate(mm.group(3).trim().replaceAll("\\s+", " "), 90);
                    if (!"if".equals(name) && !"for".equals(name) && !"while".equals(name) && !"switch".equals(name)) {
                        signatures.add(ret + " " + name + "(" + params + ")");
                    }
                }
            }
        }
        return new FileContract(relPath, "java", pkg, symbols, imports, signatures, routes, tables);
    }

    private static FileContract parsePython(String relPath, String content) {
        String modPath = relPath.replace('/', '.');
        if (modPath.endsWith(".py")) {
            modPath = modPath.substring(0, modPath.length() - 3);
        }
        if (modPath.endsWith(".__init__")) {
            modPath = modPath.substring(0, modPath.length() - ".__init__".length());
        }
        Set<String> symbols = new LinkedHashSet<>();
        symbols.add(modPath);
        Set<String> imports = new LinkedHashSet<>();
        List<String> signatures = new ArrayList<>();
        List<String> routes = new ArrayList<>();
        List<String> tables = new ArrayList<>();

        for (String rawLine : content.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Matcher fi = PY_FROM_IMPORT.matcher(trimmed);
            if (fi.find()) {
                String baseMod = fi.group(1).trim();
                imports.add(baseMod);
                for (String item : fi.group(2).split(",")) {
                    String sym = item.trim().split("\\s+as\\s+")[0].trim();
                    if (!sym.isEmpty() && !"*".equals(sym)) {
                        imports.add(baseMod + "." + sym);
                    }
                }
                continue;
            }
            Matcher im = PY_IMPORT.matcher(trimmed);
            if (im.find()) {
                for (String item : im.group(1).split(",")) {
                    String mod = item.trim().split("\\s+as\\s+")[0].trim();
                    if (!mod.isEmpty()) {
                        imports.add(mod);
                    }
                }
                continue;
            }
            Matcher rm = PY_ROUTE.matcher(trimmed);
            if (rm.find()) {
                if (routes.size() < 12) routes.add("@" + truncate(rm.group(1), 90));
                continue;
            }
            Matcher cm = PY_CLASS.matcher(rawLine);
            if (cm.find()) {
                String cls = cm.group(1);
                String bases = cm.group(2) != null ? cm.group(2) : "";
                symbols.add(cls);
                symbols.add(modPath + "." + cls);
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    signatures.add("class " + cls + truncate(bases, 60));
                }
                continue;
            }
            Matcher dm = PY_DEF.matcher(rawLine);
            if (dm.find()) {
                String isAsync = dm.group(1) != null ? "async " : "";
                String fn = dm.group(2);
                if (fn.startsWith("_") && !"__init__".equals(fn)) {
                    continue;
                }
                String args = truncate(dm.group(3).trim().replaceAll("\\s+", " "), 80);
                String ret = dm.group(4) != null ? " -> " + truncate(dm.group(4).trim(), 40) : "";
                symbols.add(fn);
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    signatures.add(isAsync + "def " + fn + "(" + args + ")" + ret);
                }
            }
            Matcher sq = SQL_CREATE_TABLE.matcher(trimmed);
            if (sq.find()) {
                String tbl = sq.group(1);
                if (!tables.contains(tbl)) tables.add(tbl);
            }
        }
        return new FileContract(relPath, "python", modPath, symbols, imports, signatures, routes, tables);
    }

    private static FileContract parseTsJs(String relPath, String content) {
        Set<String> symbols = new LinkedHashSet<>();
        Set<String> imports = new LinkedHashSet<>();
        List<String> signatures = new ArrayList<>();
        List<String> routes = new ArrayList<>();

        for (String rawLine : content.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("//")) {
                continue;
            }
            Matcher im = TS_IMPORT.matcher(trimmed);
            if (im.find()) {
                imports.add(im.group(1));
            }
            Matcher rm = TS_ROUTE.matcher(trimmed);
            if (rm.find() && routes.size() < 12) {
                routes.add(rm.group(1).toUpperCase(Locale.ROOT) + " " + rm.group(2));
            }
            Matcher em = TS_EXPORT.matcher(trimmed);
            if (em.find()) {
                String kind = em.group(1);
                String name = em.group(2);
                String tail = em.group(3) != null ? truncate(em.group(3).trim(), 70) : "";
                symbols.add(name);
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    signatures.add("export " + kind + " " + name + (tail.isEmpty() ? "" : " " + tail));
                }
                if ("GET".equals(name) || "POST".equals(name) || "PUT".equals(name)
                        || "DELETE".equals(name) || "PATCH".equals(name)) {
                    routes.add(name + " " + relPath);
                }
            }
        }
        return new FileContract(relPath, "ts/js", "", symbols, imports, signatures, routes, List.of());
    }

    private static FileContract parseSql(String relPath, String content) {
        Set<String> symbols = new LinkedHashSet<>();
        List<String> signatures = new ArrayList<>();
        List<String> tables = new ArrayList<>();

        for (String rawLine : content.split("\\r?\\n")) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            Matcher cm = SQL_CREATE_TABLE.matcher(trimmed);
            if (cm.find()) {
                String tbl = cm.group(1);
                if (!tables.contains(tbl)) tables.add(tbl);
                symbols.add(tbl.toLowerCase(Locale.ROOT));
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    signatures.add("CREATE TABLE " + tbl);
                }
                continue;
            }
            Matcher am = SQL_ALTER_TABLE.matcher(trimmed);
            if (am.find()) {
                String tbl = am.group(1);
                if (!tables.contains(tbl)) tables.add(tbl);
                symbols.add(tbl.toLowerCase(Locale.ROOT));
                if (signatures.size() < MAX_SIGNATURES_PER_FILE) {
                    signatures.add(truncate(trimmed, 90));
                }
            }
        }
        return new FileContract(relPath, "sql", "", symbols, Set.of(), signatures, List.of(), tables);
    }

    private static RepoContractGraph linkDependencies(String repoKey, String headSha, Map<String, FileContract> contracts) {
        Map<String, Set<String>> forward = new LinkedHashMap<>();
        Map<String, Set<String>> reverse = new LinkedHashMap<>();
        Map<String, List<String>> bySymbol = new HashMap<>();
        Map<String, List<String>> byTableLower = new HashMap<>();
        Map<String, List<String>> byPackage = new HashMap<>();

        for (FileContract fc : contracts.values()) {
            forward.put(fc.path(), new LinkedHashSet<>());
            reverse.put(fc.path(), new LinkedHashSet<>());
            for (String sym : fc.declaredSymbols()) {
                bySymbol.computeIfAbsent(sym, k -> new ArrayList<>()).add(fc.path());
            }
            for (String tbl : fc.tables()) {
                byTableLower.computeIfAbsent(tbl.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(fc.path());
            }
            if (fc.packageName() != null && !fc.packageName().isBlank()) {
                byPackage.computeIfAbsent(fc.packageName(), k -> new ArrayList<>()).add(fc.path());
            }
        }

        for (FileContract fc : contracts.values()) {
            String src = fc.path();
            for (String imp : fc.imports()) {
                resolveImportTargets(src, fc, imp, contracts, bySymbol, byPackage).forEach(target -> {
                    if (!target.equals(src)) {
                        forward.get(src).add(target);
                        reverse.get(target).add(src);
                    }
                });
            }
            // Cross-link tables referenced in @Table or SQL files sharing the same table name
            for (String tbl : fc.tables()) {
                for (String target : byTableLower.getOrDefault(tbl.toLowerCase(Locale.ROOT), List.of())) {
                    if (!target.equals(src)) {
                        forward.get(src).add(target);
                        reverse.get(target).add(src);
                    }
                }
            }
        }

        long bytes = 128L + strBytes(repoKey) + strBytes(headSha);
        for (FileContract fc : contracts.values()) {
            bytes += fc.estimatedBytes();
        }
        for (Map.Entry<String, Set<String>> e : forward.entrySet()) {
            bytes += 32L + e.getValue().size() * 48L;
        }
        for (Map.Entry<String, Set<String>> e : reverse.entrySet()) {
            bytes += 32L + e.getValue().size() * 48L;
        }
        return new RepoContractGraph(
                repoKey,
                headSha,
                Collections.unmodifiableMap(contracts),
                unmodifiableNested(forward),
                unmodifiableNested(reverse),
                bytes
        );
    }

    private static Set<String> resolveImportTargets(
            String srcPath,
            FileContract srcContract,
            String imp,
            Map<String, FileContract> allContracts,
            Map<String, List<String>> bySymbol,
            Map<String, List<String>> byPackage) {
        Set<String> targets = new LinkedHashSet<>();
        if (imp == null || imp.isBlank()) {
            return targets;
        }

        // 1. Exact qualified symbol match (Java FQN or Python module.symbol)
        List<String> exact = bySymbol.get(imp);
        if (exact != null) {
            targets.addAll(exact);
        }

        // 2. Java wildcard import (com.example.dto.*)
        if (imp.endsWith(".*")) {
            String pkg = imp.substring(0, imp.length() - 2);
            List<String> inPkg = byPackage.get(pkg);
            if (inPkg != null) {
                targets.addAll(inPkg);
            }
        }

        // 3. Python module path (app.storage -> app/storage.py or app/storage/__init__.py)
        if ("python".equals(srcContract.language())) {
            String relMod = imp.startsWith(".")
                    ? resolveRelativePythonModule(srcPath, imp)
                    : imp.replace('.', '/');
            if (!relMod.isEmpty()) {
                for (String cand : List.of(relMod + ".py", relMod + "/__init__.py", "src/" + relMod + ".py")) {
                    if (allContracts.containsKey(cand)) {
                        targets.add(cand);
                    }
                }
                int lastSlash = relMod.lastIndexOf('/');
                if (lastSlash > 0) {
                    String parentMod = relMod.substring(0, lastSlash);
                    for (String cand : List.of(parentMod + ".py", parentMod + "/__init__.py")) {
                        if (allContracts.containsKey(cand)) {
                            targets.add(cand);
                        }
                    }
                }
            }
        }

        // 4. TS/JS relative import ('./foo', '../shared/types')
        if ("ts/js".equals(srcContract.language()) && (imp.startsWith("./") || imp.startsWith("../"))) {
            String resolved = resolveRelativePath(srcPath, imp);
            for (String ext : List.of("", ".ts", ".tsx", ".js", ".jsx", ".mjs", ".svelte", "/index.ts", "/index.tsx", "/index.js")) {
                String cand = resolved + ext;
                if (allContracts.containsKey(cand)) {
                    targets.add(cand);
                }
            }
        }

        return targets;
    }

    private static String resolveRelativePythonModule(String srcPath, String imp) {
        int dots = 0;
        while (dots < imp.length() && imp.charAt(dots) == '.') {
            dots++;
        }
        String rest = imp.substring(dots).replace('.', '/');
        Path dir = Path.of(srcPath).getParent();
        for (int i = 1; i < dots && dir != null; i++) {
            dir = dir.getParent();
        }
        if (dir == null) {
            return rest;
        }
        String base = dir.toString().replace('\\', '/');
        return rest.isEmpty() ? base : base + "/" + rest;
    }

    private static String resolveRelativePath(String srcPath, String relImport) {
        Path parent = Path.of(srcPath).getParent();
        Path resolved = (parent != null ? parent.resolve(relImport) : Path.of(relImport)).normalize();
        return resolved.toString().replace('\\', '/');
    }

    private static RepoContractGraph getOrBuildGraph(
            String repoKey,
            String headSha,
            boolean[] cacheHitOut,
            java.util.function.Supplier<RepoContractGraph> builder) {
        String effectiveSha = (headSha != null && !headSha.isBlank()) ? headSha : "NO_GIT";
        String cacheKey = repoKey + "@" + effectiveSha;
        if (!"NO_GIT".equals(effectiveSha)) {
            synchronized (ContractSkeletonExtractor.class) {
                RepoContractGraph cached = GRAPH_CACHE.get(cacheKey);
                if (cached != null) {
                    cacheHitOut[0] = true;
                    return cached;
                }
            }
        }
        cacheHitOut[0] = false;
        RepoContractGraph built = builder.get();
        if (built != null && !"NO_GIT".equals(effectiveSha)) {
            putInCache(cacheKey, built);
        }
        return built;
    }

    private static long cachedEntryBytes(RepoContractGraph graph) {
        return graph == null ? 0L : Math.max(256L, graph.estimatedBytes());
    }

    private static synchronized void putInCache(String cacheKey, RepoContractGraph graph) {
        long entryBytes = cachedEntryBytes(graph);
        if (entryBytes > MAX_CACHE_BYTES) {
            return;
        }
        RepoContractGraph prev = GRAPH_CACHE.remove(cacheKey);
        if (prev != null) {
            currentCacheBytes = Math.max(0L, currentCacheBytes - cachedEntryBytes(prev));
        }
        while (!GRAPH_CACHE.isEmpty() && currentCacheBytes + entryBytes > MAX_CACHE_BYTES) {
            Iterator<Map.Entry<String, RepoContractGraph>> it = GRAPH_CACHE.entrySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            Map.Entry<String, RepoContractGraph> eldest = it.next();
            it.remove();
            currentCacheBytes = Math.max(0L, currentCacheBytes - cachedEntryBytes(eldest.getValue()));
        }
        GRAPH_CACHE.put(cacheKey, graph);
        currentCacheBytes += entryBytes;
    }

    private static RepoContractGraph buildGraphFromWorkspace(String repoKey, String headSha, Path workspaceDir) {
        List<String> allFiles = ActualistRepoFileIndex.indexWorkspaceFiles(workspaceDir.toFile());
        Map<String, String> contents = new LinkedHashMap<>();
        int count = 0;
        for (String rel : allFiles) {
            if (count >= MAX_INDEXED_SOURCE_FILES) {
                break;
            }
            if (!isSupportedSourceFile(rel)) {
                continue;
            }
            Path p = workspaceDir.resolve(rel).normalize();
            if (!p.startsWith(workspaceDir.toAbsolutePath().normalize()) && !p.startsWith(workspaceDir.normalize())) {
                continue;
            }
            try {
                if (Files.isRegularFile(p) && Files.size(p) <= MAX_FILE_READ_BYTES) {
                    contents.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                    count++;
                }
            } catch (Exception ignored) {
            }
        }
        return buildGraphFromMap(repoKey, headSha, contents);
    }

    private static RepoContractGraph buildGraphFromBareMirror(String repoKey, String headSha, File bareMirrorDir) {
        List<String> files = listBareMirrorFiles(bareMirrorDir, headSha);
        Map<String, String> contents = new LinkedHashMap<>();
        int count = 0;
        for (String rel : files) {
            if (count >= MAX_INDEXED_SOURCE_FILES) {
                break;
            }
            if (!isSupportedSourceFile(rel)) {
                continue;
            }
            String text = readBareMirrorFile(bareMirrorDir, headSha, rel);
            if (text != null && text.length() <= MAX_FILE_READ_BYTES) {
                contents.put(rel, text);
                count++;
            }
        }
        return buildGraphFromMap(repoKey, headSha, contents);
    }

    static String resolveGitHeadSha(File dir, boolean bare) {
        if (dir == null || !dir.exists()) {
            return "";
        }
        Process p = null;
        try {
            List<String> cmd = bare
                    ? List.of("git", "--git-dir=" + dir.getAbsolutePath(), "rev-parse", "HEAD")
                    : List.of("git", "-C", dir.getAbsolutePath(), "rev-parse", "HEAD");
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String ln = r.readLine();
                if (ln != null) out.append(ln.trim());
            }
            boolean ok = p.waitFor(5, TimeUnit.SECONDS);
            if (!ok) {
                p.destroyForcibly();
                return "";
            }
            if (p.exitValue() == 0) {
                String sha = out.toString();
                if (sha.matches("[0-9a-fA-F]{7,40}")) {
                    return sha;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        return "";
    }

    private static List<String> listBareMirrorFiles(File bareMirrorDir, String headSha) {
        List<String> res = new ArrayList<>();
        Process p = null;
        try {
            p = new ProcessBuilder("git", "--git-dir=" + bareMirrorDir.getAbsolutePath(),
                    "ls-tree", "-r", "--name-only", headSha)
                    .redirectErrorStream(true)
                    .start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String s = line.trim();
                    if (!s.isEmpty() && !isIgnoredPath(s)) {
                        res.add(s);
                    }
                }
            }
            if (!p.waitFor(8, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        return res;
    }

    private static String readBareMirrorFile(File bareMirrorDir, String headSha, String relPath) {
        Process p = null;
        try {
            p = new ProcessBuilder("git", "--git-dir=" + bareMirrorDir.getAbsolutePath(),
                    "show", headSha + ":" + relPath)
                    .redirectErrorStream(false)
                    .start();
            byte[] bytes = p.getInputStream().readNBytes(MAX_FILE_READ_BYTES + 1);
            boolean ok = p.waitFor(5, TimeUnit.SECONDS);
            if (!ok) {
                p.destroyForcibly();
                return null;
            }
            if (p.exitValue() == 0 && bytes.length <= MAX_FILE_READ_BYTES) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
            }
        }
        return null;
    }

    public static boolean isSupportedSourceFile(String relPath) {
        if (relPath == null || relPath.isBlank() || isIgnoredPath(relPath)) {
            return false;
        }
        String lower = relPath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".java")
                || lower.endsWith(".py")
                || lower.endsWith(".ts")
                || lower.endsWith(".tsx")
                || lower.endsWith(".js")
                || lower.endsWith(".jsx")
                || lower.endsWith(".mjs")
                || lower.endsWith(".cjs")
                || lower.endsWith(".svelte")
                || lower.endsWith(".sql");
    }

    private static boolean isIgnoredPath(String relPath) {
        String norm = relPath.replace('\\', '/');
        return norm.startsWith(".git/") || norm.startsWith("node_modules/")
                || norm.startsWith("target/") || norm.startsWith("build/")
                || norm.startsWith("dist/") || norm.startsWith(".eneik/")
                || norm.startsWith(".venv/") || norm.contains("/__pycache__/")
                || norm.startsWith("__pycache__/");
    }

    private static OneHopContractResult emptyResult(Collection<String> seedFiles) {
        Set<String> norm = normalizePaths(seedFiles);
        return new OneHopContractResult("", false, List.copyOf(norm), List.of(), norm, "");
    }

    private static Set<String> normalizePaths(Collection<String> paths) {
        Set<String> out = new LinkedHashSet<>();
        if (paths == null) {
            return out;
        }
        for (String p : paths) {
            String n = normalizeRelPath(p);
            if (!n.isEmpty()) {
                out.add(n);
            }
        }
        return out;
    }

    static String normalizeRelPath(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        return s;
    }

    private static Map<String, Set<String>> unmodifiableNested(Map<String, Set<String>> map) {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : map.entrySet()) {
            copy.put(e.getKey(), Collections.unmodifiableSet(e.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static long strBytes(String s) {
        return s == null ? 0L : 40L + (long) s.length() * 2L;
    }
}
