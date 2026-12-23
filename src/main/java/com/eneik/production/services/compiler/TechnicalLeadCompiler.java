package com.eneik.production.services.compiler;

import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.BottleneckAwarePriorityService;
import com.eneik.production.services.FeatureService;
import com.eneik.production.services.gate.GateOrchestrator;
import com.eneik.production.services.task.TaskTitleBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

@Service
public class TechnicalLeadCompiler {

    private static final Logger log = LoggerFactory.getLogger(TechnicalLeadCompiler.class);

    // Law 26 (2026-09-06, product namespace). Measured: this compiler predicted file scopes for a client
    // product under com/eneik/production - the FACTORY's own package - four times for InternalService.java
    // alone, plus InternalEntity.java, InternalSecurityService.java and a V_NEXT__internal.sql migration.
    // The product's real namespace is com.eneik.epidemiology, read out of its running app.jar, and no file
    // by those names exists in the factory either: the planner took "here" from its own static context and
    // carried it into someone else's repository (INDEXICAL_CONTEXT_LOCK, D006).
    //
    // The cross-epic collision guard below did remove those paths, but for the wrong reason - it strips a
    // path because ANOTHER EPIC claims it. Two epics predicting the same non-existent factory path were
    // reconciled with each other instead of rejected, and a single occurrence would have passed untouched.
    // A coincidence of output is not a prohibition (PROHIBITION_AS_CODE, D006: a prohibition is an
    // executable refusal path with a stated reason and a test, not a line in a document).
    //
    // The root is DERIVED from this class's own package rather than written as a literal, so the
    // prohibition follows the factory if it is ever renamed and cannot drift away from what it names.
    static final String FACTORY_PACKAGE_ROOT = factoryPackageRoot();

    private static String factoryPackageRoot() {
        String[] parts = TechnicalLeadCompiler.class.getPackageName().split("\\.");
        return parts.length >= 3 ? String.join(".", parts[0], parts[1], parts[2])
                : TechnicalLeadCompiler.class.getPackageName();
    }

    /**
     * Paths that lie inside the factory's own package. Pure: no repository, no project, no I/O, so the
     * prohibition is testable on its own (LAMBDA_CORE_REDUCTION, D008) instead of only through the guard.
     */
    static java.util.List<String> pathsInFactoryNamespace(java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return java.util.List.of();
        }
        String segment = "/" + FACTORY_PACKAGE_ROOT.replace('.', '/') + "/";
        java.util.List<String> offending = new java.util.ArrayList<>();
        for (String path : paths) {
            if (path != null && ("/" + path).contains(segment)) {
                offending.add(path);
            }
        }
        return offending;
    }

    public enum NamespaceAuditStatus {
        ADMISSIBLE,
        VIOLATION,
        UNKNOWN_NAMESPACE
    }

    public record NamespaceAuditResult(
            NamespaceAuditStatus status,
            java.util.List<String> offendingPaths,
            String reason
    ) {}

    /**
     * Three-outcome audit of paths against the product's declared namespace or stack (Law 26 / D006 / INDEXICAL_CONTEXT_LOCK):
     * - ADMISSIBLE: all paths lie within the declared product namespace and stack (or are stack-neutral).
     * - VIOLATION: paths explicitly violate declared namespace/stack (factory package root, foreign stack, Flyway without Flyway, or Java path outside product package).
     * - UNKNOWN_NAMESPACE: paths require a Java package namespace, but the product namespace has not been established on the project (no silent pass).
     * Pure: no I/O, testable directly with mock or literal arguments.
     */
    public static NamespaceAuditResult auditPathsAgainstNamespace(
            String productNamespace,
            boolean hasFlyway,
            boolean isNextJsOrNode,
            java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return new NamespaceAuditResult(NamespaceAuditStatus.ADMISSIBLE, java.util.List.of(), "Empty scope is admissible");
        }
        java.util.List<String> violating = new java.util.ArrayList<>();
        java.util.List<String> unverified = new java.util.ArrayList<>();

        String factorySegment = "/" + FACTORY_PACKAGE_ROOT.replace('.', '/') + "/";
        String productPkgDir = (productNamespace != null && !productNamespace.isBlank())
                ? productNamespace.trim().replace('.', '/')
                : null;

        for (String path : paths) {
            if (path == null || path.isBlank()) {
                continue;
            }
            String normalized = path.startsWith("/") ? path.substring(1) : path;

            // 1. Factory package root violation (Law 26 core)
            if (("/" + normalized).contains(factorySegment)) {
                violating.add(path);
                continue;
            }

            // 2. Flyway migration without Flyway support
            if (!hasFlyway && (normalized.startsWith(FLYWAY_MIGRATION_DIR + "/") || normalized.equals(FLYWAY_MIGRATION_DIR))) {
                violating.add(path);
                continue;
            }

            if (!isNextJsOrNode) {
                // Java / Spring Boot stack
                // Next.js App router & Prisma paths are foreign to a Java stack
                if (normalized.startsWith("src/app/") || normalized.startsWith("prisma/")) {
                    violating.add(path);
                    continue;
                }

                // Java source/test paths: require declared product package
                boolean isJavaPath = (normalized.startsWith("src/main/java/") || normalized.startsWith("src/test/java/"))
                        && normalized.endsWith(".java");
                if (isJavaPath) {
                    if (productPkgDir != null) {
                        String prefixMain = "src/main/java/" + productPkgDir + "/";
                        String prefixTest = "src/test/java/" + productPkgDir + "/";
                        if (!normalized.startsWith(prefixMain) && !normalized.startsWith(prefixTest)) {
                            violating.add(path);
                            continue;
                        }
                    } else {
                        // Product namespace is NOT configured / unknown
                        unverified.add(path);
                        continue;
                    }
                }
            } else {
                // JavaScript / TypeScript (Next.js / Node) stack
                // Java source/test/resources paths are foreign to a Node/Next.js stack
                if (normalized.startsWith("src/main/java/") || normalized.startsWith("src/test/java/") || normalized.startsWith("src/main/resources/")) {
                    violating.add(path);
                    continue;
                }
            }
        }

        if (!violating.isEmpty()) {
            java.util.List<String> allOffending = new java.util.ArrayList<>(violating);
            allOffending.addAll(unverified);
            return new NamespaceAuditResult(
                    NamespaceAuditStatus.VIOLATION,
                    allOffending,
                    "Paths violate product namespace or stack: " + violating
            );
        }

        if (!unverified.isEmpty()) {
            return new NamespaceAuditResult(
                    NamespaceAuditStatus.UNKNOWN_NAMESPACE,
                    unverified,
                    "Product namespace is not established for project; cannot verify Java file scope: " + unverified
            );
        }

        return new NamespaceAuditResult(
                NamespaceAuditStatus.ADMISSIBLE,
                java.util.List.of(),
                "All paths are admissible within product namespace and stack"
        );
    }

    public static java.util.List<String> pathsOutsideProductNamespace(
            String productNamespace,
            boolean hasFlyway,
            boolean isNextJsOrNode,
            java.util.List<String> paths) {
        return auditPathsAgainstNamespace(productNamespace, hasFlyway, isNextJsOrNode, paths).offendingPaths();
    }

    public static NamespaceAuditResult auditPathsAgainstNamespace(ProjectEntity project, java.util.List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return new NamespaceAuditResult(NamespaceAuditStatus.ADMISSIBLE, java.util.List.of(), "Empty scope is admissible");
        }
        String productNamespace = resolveEffectiveProductNamespace(project);
        boolean hasFlyway = isFlywayConfigured(project);
        boolean isNextJs = isNextJsConfigured(project);
        return auditPathsAgainstNamespace(productNamespace, hasFlyway, isNextJs, paths);
    }

    static String resolveEffectiveProductNamespace(ProjectEntity project) {
        if (project == null) {
            return null;
        }
        String declared = project.resolveProductNamespace();
        if (declared != null && !declared.isBlank()) {
            return declared;
        }
        java.util.List<String> mirrorFiles = listBareMirrorFiles(project);
        for (String rel : mirrorFiles) {
            if (rel.startsWith("src/main/java/") && rel.endsWith("Application.java")) {
                String pkgPart = rel.substring("src/main/java/".length());
                int lastSlash = pkgPart.lastIndexOf('/');
                if (lastSlash > 0) {
                    return pkgPart.substring(0, lastSlash).replace('/', '.');
                }
            }
        }
        for (String rel : mirrorFiles) {
            if (rel.startsWith("src/main/java/") && rel.endsWith(".java")) {
                String[] parts = rel.substring("src/main/java/".length()).split("/");
                if (parts.length >= 4) {
                    return parts[0] + "." + parts[1] + "." + parts[2];
                }
            }
        }
        return null;
    }

    static ContractSkeletonExtractor.OneHopContractResult extractContractSkeletonForProject(
            ProjectEntity project,
            java.util.Collection<String> seedPaths) {
        if (project == null || seedPaths == null || seedPaths.isEmpty()) {
            return null;
        }
        try {
            String workspacePath = project.getWorkspacePath();
            if (workspacePath != null && !workspacePath.isBlank()) {
                java.io.File ws = new java.io.File(workspacePath);
                if (ws.isDirectory()) {
                    return ContractSkeletonExtractor.extractForWorkspace(ws.toPath(), seedPaths, seedPaths);
                }
            }
            if (project.getName() != null && !project.getName().isBlank()) {
                String sanitized = project.getName().trim().replaceAll("[^a-zA-Z0-9._-]", "_") + ".git";
                java.io.File mirrorDir = new java.io.File("/var/lib/eneik/mirrors", sanitized);
                if (mirrorDir.isDirectory()) {
                    return ContractSkeletonExtractor.extractForBareMirror(mirrorDir, seedPaths, seedPaths);
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static java.util.List<String> listBareMirrorFiles(ProjectEntity project) {
        if (project == null || project.getName() == null || project.getName().isBlank()) {
            return java.util.List.of();
        }
        String sanitized = project.getName().trim().replaceAll("[^a-zA-Z0-9._-]", "_") + ".git";
        java.io.File mirrorDir = new java.io.File("/var/lib/eneik/mirrors", sanitized);
        if (!mirrorDir.exists()) {
            return java.util.List.of();
        }
        java.util.List<String> result = new java.util.ArrayList<>();
        try {
            Process p = new ProcessBuilder("git", "--git-dir=" + mirrorDir.getAbsolutePath(), "ls-tree", "-r", "--name-only", "HEAD")
                    .redirectErrorStream(true)
                    .start();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String pathStr = line.trim();
                    if (pathStr.isEmpty()) continue;
                    if (pathStr.startsWith("target/") || pathStr.startsWith("node_modules/")
                            || pathStr.startsWith(".git/") || pathStr.startsWith(".eneik/")
                            || pathStr.startsWith("bin/") || pathStr.startsWith(".m2-cache/")
                            || pathStr.endsWith(".class")) {
                        continue;
                    }
                    result.add(pathStr);
                }
            }
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        return result;
    }

    public static java.util.List<String> pathsOutsideProductNamespace(ProjectEntity project, java.util.List<String> paths) {
        return auditPathsAgainstNamespace(project, paths).offendingPaths();
    }

    static boolean isFlywayConfigured(ProjectEntity project) {
        if (project == null) {
            return false;
        }
        if (project.getNextFlywayVersion() != null) {
            return true;
        }
        String workspacePath = project.getWorkspacePath();
        if (workspacePath != null && !workspacePath.isBlank()) {
            java.io.File ws = new java.io.File(workspacePath);
            if (ws.exists()) {
                if (new java.io.File(ws, "src/main/resources/db/migration").exists()) {
                    return true;
                }
                java.io.File pom = new java.io.File(ws, "pom.xml");
                if (pom.exists() && fileContainsSubstring(pom, "flyway")) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean isNextJsConfigured(ProjectEntity project) {
        if (project == null) {
            return false;
        }
        String workspacePath = project.getWorkspacePath();
        if (workspacePath != null && !workspacePath.isBlank()) {
            java.io.File ws = new java.io.File(workspacePath);
            if (ws.exists()) {
                if (new java.io.File(ws, "next.config.ts").exists()
                        || new java.io.File(ws, "next.config.js").exists()) {
                    return true;
                }
                java.io.File pkg = new java.io.File(ws, "package.json");
                if (pkg.exists() && !new java.io.File(ws, "pom.xml").exists() && fileContainsSubstring(pkg, "\"next\"")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean fileContainsSubstring(java.io.File file, String sub) {
        try {
            return java.nio.file.Files.readString(file.toPath()).contains(sub);
        } catch (Exception e) {
            return false;
        }
    }

    static String detectStackTagForProject(ProjectEntity project,
                                           java.util.Collection<String> fileScopePaths,
                                           String taskDescription) {
        String joinedPaths = fileScopePaths != null ? String.join(" ", fileScopePaths) : "";
        return com.eneik.production.kaizen.service.KaizenService.detectStackTag(
                project, joinedPaths, "", taskDescription);
    }

    private final WishlistRepository wishlistRepository;
    private final TaskRepository taskRepository;
    private final ProjectRepository projectRepository;
    private final RoleRepository roleRepository;
    private final ProjectGenerationStateRepository projectGenerationStateRepository;
    private final GateOrchestrator gateOrchestrator;
    private final BottleneckAwarePriorityService bottleneckAwarePriorityService;
    private final ObjectMapper objectMapper;
    private final ProjectHotspotFileRepository projectHotspotFileRepository;
    private final FeatureService featureService;
    private final com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService;
    private final ProjectFileClaimRepository projectFileClaimRepository;
    private final com.eneik.production.services.GeminiContextService geminiContextService;
    private final com.eneik.production.kaizen.service.DefectJournalService defectJournalService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.philosophy.BarcanMarcusPatternEngine barcanPatternEngine =
            new com.eneik.production.services.philosophy.BarcanMarcusPatternEngine();

    public void setBarcanPatternEngine(com.eneik.production.services.philosophy.BarcanMarcusPatternEngine barcanPatternEngine) {
        this.barcanPatternEngine = barcanPatternEngine;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.kaizen.service.KaizenService kaizenService;

    public void setKaizenService(com.eneik.production.kaizen.service.KaizenService kaizenService) {
        this.kaizenService = kaizenService;
    }

    private static final String TECH_LEAD_ROLE_TAG = "BARCAN-TAG-09";
    private static final String FLYWAY_MIGRATION_DIR = "src/main/resources/db/migration";

    // How many relevance-ranked excerpts of the root brief a single slice's task description may include -
    // deliberately small: this is meant to be the excerpt genuinely relevant to one slice, not a second
    // copy of the whole document under a different name.
    private static final int ORIGINAL_BRIEF_RETRIEVAL_TOP_K = 6;
    // Outer safety cap on the retrieved/fallback text, mirrors GeminiContextService.RAW_FALLBACK_MAX_CHARS -
    // not the real scoping mechanism (retrieval top-K is), just a last-resort bound so a degraded raw
    // fallback (RAG unavailable) can never reproduce the old unbounded-dump behavior.
    private static final int RAW_BRIEF_FALLBACK_MAX_CHARS = 8000;

    public TechnicalLeadCompiler(WishlistRepository wishlistRepository,
                                 TaskRepository taskRepository,
                                 ProjectRepository projectRepository,
                                 RoleRepository roleRepository,
                                 ProjectGenerationStateRepository projectGenerationStateRepository,
                                 GateOrchestrator gateOrchestrator,
                                 BottleneckAwarePriorityService bottleneckAwarePriorityService,
                                 ObjectMapper objectMapper,
                                 ProjectHotspotFileRepository projectHotspotFileRepository,
                                 FeatureService featureService,
                                 com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService,
                                 ProjectFileClaimRepository projectFileClaimRepository,
                                 com.eneik.production.services.GeminiContextService geminiContextService,
                                 com.eneik.production.kaizen.service.DefectJournalService defectJournalService) {
        this.wishlistRepository = wishlistRepository;
        this.taskRepository = taskRepository;
        this.projectRepository = projectRepository;
        this.roleRepository = roleRepository;
        this.projectGenerationStateRepository = projectGenerationStateRepository;
        this.gateOrchestrator = gateOrchestrator;
        this.bottleneckAwarePriorityService = bottleneckAwarePriorityService;
        this.objectMapper = objectMapper;
        this.projectHotspotFileRepository = projectHotspotFileRepository;
        this.featureService = featureService;
        this.gitHubPullRequestService = gitHubPullRequestService;
        this.projectFileClaimRepository = projectFileClaimRepository;
        this.geminiContextService = geminiContextService;
        this.defectJournalService = defectJournalService;
    }

    /**
     * Operator directive 2026-07-24 (a real live incident found by monitoring, not speculative): the
     * original per-call implementation below did its own findById+save on ProjectEntity every single time
     * a Data-Schema task was created - 4 separate writes to the `projects` row in rapid succession for one
     * decomposition batch. Confirmed live on test-thirty-seventh: this new write pressure (only ~8 total
     * call sites write to `projects` in the whole codebase; this was a new one) coincided with a
     * PessimisticLockingFailureException retry storm (7 failed attempts, ~7 minutes, H2 "Timeout trying to
     * lock table PROJECTS") on `reconcileStrandedPrOpenedWorkflows`. This holder lets one whole compile
     * batch (all epics for one wishlist - see ProjectFlowService.buildTaskGraphFromSlices) share ONE
     * in-memory counter, reserving numbers purely in memory and persisting to the DB exactly ONCE via
     * {@link #flushFlywayVersionReservation}, instead of once per Data-Schema task.
     */
    /**
     * Vestigial - {@link #reserveNextFlywayVersion} no longer needs a shared mutable counter (see its
     * javadoc), so this holder carries no state anymore. Kept as an empty class only so every existing call
     * site's signature (threaded through several batch-building methods in this class and
     * ProjectFlowService) keeps compiling unchanged.
     */
    public static final class FlywayVersionReservation {
    }

    private static final java.time.format.DateTimeFormatter FLYWAY_VERSION_TIMESTAMP =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS").withZone(java.time.ZoneOffset.UTC);

    // Guarantees strictly-increasing values even for two calls issued in the same millisecond (a
    // synchronous per-epic loop can easily do this) - never persisted, never seeded from any repo state,
    // so a JVM restart just resumes from real wall-clock time with no continuity requirement.
    private static final java.util.concurrent.atomic.AtomicLong LAST_FLYWAY_VERSION_MILLIS =
            new java.util.concurrent.atomic.AtomicLong(0);

    /**
     * Operator directive 2026-07-24 ("я уверен это давно решено математически" - after two live incidents
     * in one session: PR#32 got "found more than one migration with version 4" because two DIFFERENT
     * feature-thread branches each independently reserved V4 via the old DB-counter mechanism below, and
     * neither branch's compile batch could see what version the OTHER branch's still-open, not-yet-merged
     * work had already claimed - the counter only ever knew "the highest version on main," which is
     * necessarily blind to any open sibling thread). The old mechanism (a single mutable `nextFlywayVersion`
     * counter row on ProjectEntity, read-incremented-written with no optimistic/pessimistic lock) also had
     * a genuine unprotected race even for compile batches on the SAME branch, on top of the cross-branch
     * blindness. Replaced with the standard, well-established fix for exactly this scenario (used widely
     * outside this codebase for multi-branch Flyway/database-migration workflows): a version number derived
     * from wall-clock time at millisecond resolution (`yyyyMMddHHmmssSSS`, e.g. `V20260724094512123`).
     * Two independent processes computing the same value down to the millisecond is astronomically
     * unlikely, and unlike the old counter, this needs zero shared state, zero DB row, and zero visibility
     * into what any other branch is doing - it cannot race or go stale, by construction. Note: this fixes
     * only the VERSION-NUMBER collision class. It does not by itself prevent two branches from independently
     * writing semantically duplicate migrations (same table, different version numbers) - that is a
     * separate, harder cross-branch schema-visibility problem, not a numbering problem.
     */
    public static String reserveNextFlywayVersion() {
        long millis = LAST_FLYWAY_VERSION_MILLIS.updateAndGet(prev -> Math.max(prev + 1, System.currentTimeMillis()));
        return FLYWAY_VERSION_TIMESTAMP.format(java.time.Instant.ofEpochMilli(millis));
    }

    public static String buildMandatoryFlywayInstruction(String version) {
        return "MANDATORY Flyway version (a timestamp-derived version reserved by the orchestrator - "
                + "unique by construction, never collides with any other branch's work, even work "
                + "on a sibling feature-thread branch this task's branch cannot see): IF this task "
                + "ends up needing to add a new Flyway migration file for any reason, use exactly V"
                + version
                + ". Do NOT scan the migration directory and pick your own number. Before writing any "
                + "CREATE TABLE, also check whether an existing migration already defines that exact "
                + "table (in this branch's own db/migration/ AND in what you know of already-shipped "
                + "work) - do not re-create a table that already exists elsewhere. Keep it to a "
                + "single migration file; if you genuinely need more than one, note that as a "
                + "follow-up instead of self-assigning additional version numbers. If this task does "
                + "not touch the database schema at all, ignore this instruction.";
    }

    private java.util.Optional<String> reserveNextFlywayVersion(UUID projectId, FlywayVersionReservation cache) {
        return java.util.Optional.of(reserveNextFlywayVersion());
    }

    /** No-op - {@link #reserveNextFlywayVersion} no longer defers any write here. Kept for call-site compatibility. */
    @Transactional
    public void flushFlywayVersionReservation(UUID projectId, FlywayVersionReservation cache) {
    }

    @Transactional
    public void compile(UUID wishlistId, String technicalLeadRoleTag, String jtbd, LeanValue leanValue,
                        String tocConstraintRef, String sixSigmaMetric, String dod, String acceptanceCriteria) {
        WishlistEntity wishlist = wishlistRepository.findById(wishlistId)
                .orElseThrow(() -> new IllegalArgumentException("Wishlist not found: " + wishlistId));

        wishlist.setCompiledByRole(technicalLeadRoleTag);
        wishlist.setJtbd(jtbd);
        wishlist.setLeanValue(leanValue);
        String rootConstraintRef = null;
        if (wishlist.getOriginWishlistId() != null) {
            rootConstraintRef = wishlistRepository.findById(wishlist.getOriginWishlistId())
                    .map(WishlistEntity::getTocConstraintRef)
                    .orElse(null);
        }
        // Pass 2 (Barcan Marcus LineageEnvelope): once a concrete tocConstraintRef exists on the root
        // or slice wishlist, LLM compilation output MUST NOT overwrite it.
        wishlist.setTocConstraintRef(LineageEnvelope.preserveConstraintRef(
                rootConstraintRef, wishlist.getTocConstraintRef(), tocConstraintRef));
        wishlist.setSixSigmaMetric(sixSigmaMetric);
        wishlist.setDod(dod);
        wishlist.setAcceptanceCriteria(acceptanceCriteria);

        wishlistRepository.save(wishlist);
    }

    @Transactional
    public TaskEntity createTaskFromWishlist(UUID wishlistId) {
        return createTaskFromWishlist(wishlistId, null, null, 0, 0, "standalone");
    }

    @Transactional
    public TaskEntity createTaskFromWishlist(UUID wishlistId,
                                             TaskEntity dependsOn,
                                             String emsGraphKey,
                                             int graphOrder,
                                             int graphSize,
                                             String graphEdgeReason) {
        return createTaskFromWishlist(wishlistId, dependsOn, emsGraphKey, graphOrder, graphSize, graphEdgeReason, null);
    }

    // Batch overload (2026-07-24): identical behavior, plus an optional shared FlywayVersionReservation so
    // an entire compile pass (all epics for one wishlist) can amortize its Data-Schema version reservation
    // into a single DB write instead of one per task - see reserveNextFlywayVersion's javadoc for the live
    // incident this fixes. Every other call site keeps using the 6-arg overload above (flywayCache=null),
    // unaffected.
    @Transactional
    public TaskEntity createTaskFromWishlist(UUID wishlistId,
                                             TaskEntity dependsOn,
                                             String emsGraphKey,
                                             int graphOrder,
                                             int graphSize,
                                             String graphEdgeReason,
                                             FlywayVersionReservation flywayCache) {
        WishlistEntity wishlist = wishlistRepository.findById(wishlistId)
                .orElseThrow(() -> new IllegalArgumentException("Wishlist not found: " + wishlistId));

        if (wishlist.getCompiledByRole() == null || wishlist.getCompiledByRole().isBlank()) {
            wishlist.setCompiledByRole(TECH_LEAD_ROLE_TAG);
        }

        java.util.List<String> errors = validateDefinitionOfReady(wishlist);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Definition of Ready not met:\n" + String.join("\n", errors));
        }

        ProjectEntity project = projectRepository.findById(wishlist.getProjectId())
                .orElseThrow(() -> new IllegalStateException("Project not found: " + wishlist.getProjectId()));

        if (!project.isOperational()) {
            throw new IllegalStateException("project is frozen, task compilation paused until reactivated");
        }

        ProjectGenerationStateEntity generationState = projectGenerationStateRepository.findById(project.getId()).orElse(null);
        if (generationState != null && generationState.isGenerationStopped()) {
            // generationStopped has exactly one writer in the whole codebase - stopGeneration(), called only
            // from acceptProject() - so true here means "this project was accepted at some point." The status
            // check 4 lines above already throws for any non-active project, so reaching this line at all
            // means the project's real, current ProjectStatus is active - i.e. NOT accepted. There is no
            // legitimate path back from accepted to active (activateProject refuses accepted projects by
            // design), so an active project with this flag still set is provably an orphaned leftover from a
            // status correction that happened outside the normal flow (2026-08-13 live incident,
            // test-forty-fourth: a status desync left this flag stranded true after the project's status was
            // corrected back to active) - self-heal against the real status, the actual source of truth,
            // instead of permanently blocking every future compile on a stale flag with no way to clear it.
            log.warn("Project {} has generationStopped=true but its real status is active - clearing stale "
                    + "flag (orphaned from a past acceptance/status correction) instead of blocking compilation",
                    project.getId());
            generationState.setGenerationStopped(false);
            projectGenerationStateRepository.save(generationState);
        }

        String ownerRole = targetRoleForWishlist(wishlist);
        String atomicGoal = roleAtomicGoal(wishlist, ownerRole);
        String semanticKey = semanticKey(project.getId(), ownerRole, wishlist, atomicGoal);

        if (wishlist.getStatus() == WishlistStatus.converted_to_task) {
            return findExistingSemanticTask(project.getId(), semanticKey)
                    .or(() -> taskRepository.findByProjectIdAndDescription(project.getId(), wishlist.getContent()))
                    .orElseGet(() -> taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId()).stream().findFirst().orElse(null));
        }

        // 2026-08-30 (plan 4.45). This veto used to consider a task of ANY status, including `failed`, and
        // that defeated the whole reopen mechanism at its last step. Measured on the live circuit that day:
        // V129/V132 returned two Must-Be client requirements (data export and erasure, and their
        // verification) to the flow; the very next compile pointed each of them at the dead task it was
        // meant to replace and dismissed it again -
        //
        //     19:00:38  task d55621e0 marked failed - PR#437 closed without merge on GitHub
        //     10:24:27  wishlist b8dca98a collapsed into the existing semantic duplicate task d55621e0
        //
        // What survives a failure is the REQUIREMENT, not the task identity. A `failed` task can never
        // reach done, so by Charter invariant 8 it must not occupy the slot that blocks its own
        // replacement - otherwise a requirement is unmeetable for the life of the project the moment its
        // first attempt fails, and every reopen path in the factory quietly does nothing.
        java.util.Optional<TaskEntity> duplicate = findLiveSemanticTask(project.getId(), semanticKey);
        if (duplicate.isPresent()) {
            // Ф-honesty fix (2026-07-24): this specific wishlist row never got its own task - it collapsed
            // into an already-existing semantic duplicate. `converted_to_task` previously claimed a real
            // conversion happened; `dismissed` says honestly that no separate task was spawned for it.
            wishlist.setStatus(WishlistStatus.dismissed);
            wishlistRepository.save(wishlist);
            // 2026-08-30 (plan 4.45, F39). This was the only status write to `dismissed` in the whole
            // codebase that recorded nothing at all. Measured on test-fiftieth: two Must-Be slices of the
            // client's own brief ("data export and erasure", "QA verification of data subject rights") sat
            // `dismissed` with no task and no trace, and their epic then held the entire project in
            // DECOMPOSING - and the reason they were discarded could not be recovered from anywhere. A
            // discard that names nothing cannot be checked, so it cannot be wrong; that is what makes it
            // dangerous. Says which task absorbed it, in project scope, so the record is durable.
            log.info("TechnicalLeadCompiler: wishlist {} collapsed into the existing semantic duplicate "
                            + "task {} (key {}); it is dismissed and no separate task was created for it",
                    wishlist.getId(), duplicate.get().getId(), semanticKey);
            return duplicate.get();
        }

        java.util.List<TaskEntity> createdTasks = new java.util.ArrayList<>();
        boolean isIntegrationTask = "BARCAN-TAG-00".equals(ownerRole);
        createAndSaveTask(project, wishlist, ownerRole,
                atomicGoal,
                roleSpecificDod(ownerRole, isRecoveryWork(wishlist)),
                dependsOn,
                isIntegrationTask,
                false,
                createdTasks,
                new EmsTaskMetadata(semanticKey, emsGraphKey, graphOrder, graphSize, graphEdgeReason),
                flywayCache);

        // Atomic update of wishlist status after task creation
        wishlist.setStatus(WishlistStatus.converted_to_task);
        wishlistRepository.save(wishlist);

        // Run task spec gate on all created tasks
        for (TaskEntity createdTask : createdTasks) {
            gateOrchestrator.runTaskSpecGate(createdTask);
        }

        return createdTasks.get(0);
    }

    private boolean hasUiComponent(WishlistEntity wishlist) {
        String content = wishlist.getContent();
        String jtbd = wishlist.getJtbd();
        String lower = ((content != null ? content : "") + " " + (jtbd != null ? jtbd : "")).toLowerCase(java.util.Locale.ROOT);
        return lower.contains("3d") || lower.contains("дизайн") || lower.contains("интерфейс") || 
               lower.contains("сцена") || lower.contains("управление") || lower.contains("экран") || 
               lower.contains("ui") || lower.contains("ux") || lower.contains("frontend") || 
               lower.contains("button") || lower.contains("click") || lower.contains("view") || 
               lower.contains("render") || lower.contains("figma") || lower.contains("дизайнер") || 
               lower.contains("дизайну") || lower.contains("фронтенд") || lower.contains("css");
    }

    private TaskEntity createAndSaveTask(ProjectEntity project, WishlistEntity wishlist, String roleTag,
                                         String atomicGoal, String dod, TaskEntity dependsOn,
                                         boolean isIntegrationTask, boolean hasIntegrationTask,
                                         java.util.List<TaskEntity> createdTasks,
                                         EmsTaskMetadata emsMetadata,
                                         FlywayVersionReservation flywayCache) {
        TaskEntity task = new TaskEntity();
        task.setProject(project);
        task.setTargetContext(wishlist.getTargetContext());

        java.util.Set<String> extractedRoles = extractRoleTags(wishlist);
        if (extractedRoles.isEmpty() && roleTag != null) {
            extractedRoles.add(roleTag);
        }
        String joinedRoles = String.join(", ", extractedRoles);

        String cynefin = cynefinDomain(wishlist);
        // Phase follow-up (2026-07-21, operator directive): prefer the real, structured epic-level Kano
        // (FeatureEntity.kanoClass, set explicitly by the compiler - see ProjectFlowService.
        // resolveEpicFeatureId) over the text-keyword heuristic below, when this task's wishlist actually
        // has a featureId. Falls back to the heuristic only for wishlists with no epic content recorded
        // yet (e.g. older data, or the cheap/recovery compile path that reuses a featureId without
        // reloading its content) - never fails outright.
        String kano = wishlist.getFeatureId() != null
                ? featureService.findExistingEpic(project.getId(), wishlist.getFeatureId().toString())
                        .map(f -> f.getKanoClass())
                        .filter(k -> k != null && !k.isBlank())
                        .orElseGet(() -> kanoClass(wishlist, extractedRoles))
                : kanoClass(wishlist, extractedRoles);
        // Phase fix (2026-07-24): TaskTitleBuilder's role-default titles ("API Slice", "UI Slice", etc.) are
        // deliberately generic and repeat across every slice for a role - the 4 system/meta task types
        // already got a unique shortId suffix for this exact reason (see ProjectFlowService's
        // compiler/falsification/PR-review-fallback/design-review task titles); ordinary role slices never
        // did, so the Jules session list and task titles across a project were full of indistinguishable
        // "API Slice" entries. Each slice already has its own unique wishlist id (sliceWishlist, created
        // per-slice in buildTaskGraphForOneEpic) - reuse it as the distinguishing suffix.
        LineageEnvelope lineageEnvelope = buildLineageEnvelope(project, wishlist);
        com.eneik.production.services.philosophy.BarcanMarcusPatternEngine.BarcanGuardrailBundle barcanGuardrails =
                resolveBarcanGuardrails(roleTag, wishlist, lineageEnvelope);

        String shortTitle = TaskTitleBuilder.build(roleTag, taskTitleSource(wishlist, atomicGoal))
                + " (" + shortId(wishlist.getId()) + ")";
        task.setTitle(shortTitle);
        String taskDescription = buildTaskDescription(wishlist, roleTag, atomicGoal, dod, kano, cynefin,
                flywayCache, lineageEnvelope, barcanGuardrails);
        task.setDescription(taskDescription);

        // Creation-time duplicate guard (2026-07-26) - defense in depth beyond the semantic-key check
        // above (findExistingSemanticTask), which this method's caller already applies per-wishlist. Fails
        // loud rather than silently skipping: a description match this exact (byte-for-byte, including the
        // full task-facts block) at 3+ non-terminal tasks is not a coincidence, it is the same shape as the
        // 2026-07-26 incident (a bug generating near-identical tasks unattended) - better to stop the
        // compile run and surface it than let a 4th, 5th, 6th... copy through unattended.
        long existingNonTerminalDuplicates = taskRepository.countByProjectIdAndDescriptionAndStatusNotIn(
                project.getId(), taskDescription,
                java.util.List.of(TaskStatus.done, TaskStatus.failed, TaskStatus.spike_completed));
        if (existingNonTerminalDuplicates >= 3) {
            throw new IllegalStateException("Refusing to create task for wishlist " + wishlist.getId()
                    + ": " + existingNonTerminalDuplicates + " non-terminal task(s) with this exact description "
                    + "already exist in project " + project.getId() + " - this matches the shape of the "
                    + "2026-07-26 duplicate-task-generation incident, not a legitimate coincidence.");
        }

        RoleEntity role = roleRepository.findById(roleTag)
                .orElseThrow(() -> new IllegalStateException("Role not found: " + roleTag));
        task.setRole(role);

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("source_wishlist_id", wishlist.getId().toString());
        payload.put("source_role_tag", joinedRoles);
        payload.put("short_title", shortTitle);
        payload.put("slice_title", sliceTitle(wishlist));
        String displayTitle = sliceDisplayTitle(wishlist);
        if (displayTitle != null) {
            payload.put("slice_display_title", displayTitle);
        }
        payload.put("role_atomic_goal", atomicGoal);
        payload.put("jtbd", englishMetadata(wishlist.getJtbd(), fallbackJtbd(wishlist)));
        payload.put("lean_value", wishlist.getLeanValue().name());
        payload.put("kano_class", kano);
        payload.put("cynefin_domain", cynefin);
        payload.put("toc_constraint_ref", lineageEnvelope.tocConstraintRef());
        payload.put("lineage_root_wishlist_id", lineageEnvelope.rootWishlistId() != null ? lineageEnvelope.rootWishlistId().toString() : "");
        payload.put("lineage_raw_operator_brief", lineageEnvelope.rawOperatorBrief());
        payload.put("lineage_toc_constraint_ref", lineageEnvelope.tocConstraintRef());
        payload.put("lineage_brief_sha256", lineageEnvelope.briefSha256());
        if (barcanGuardrails != null && !barcanGuardrails.patterns().isEmpty()) {
            com.fasterxml.jackson.databind.node.ArrayNode guardArr = payload.putArray("barcan_guardrails");
            for (var gp : barcanGuardrails.patterns()) {
                ObjectNode gn = guardArr.addObject();
                gn.put("pattern_id", gp.patternId());
                gn.put("philosopher_ru", gp.philosopherNameRu());
                gn.put("barcan_tag", gp.barcanTag());
                gn.put("defect_id", gp.defectId());
                gn.put("proof_obligation", gp.proofObligation());
            }
        }
        payload.put("six_sigma_metric", wishlist.getSixSigmaMetric());
        payload.put("dod", dod);
        payload.put("ems_management_system", "Eneik Management System");
        payload.put("ems_semantic_key", emsMetadata.semanticKey());
        payload.put("ems_graph_key", emsMetadata.graphKey() == null ? "" : emsMetadata.graphKey());
        payload.put("ems_graph_order", emsMetadata.graphOrder());
        payload.put("ems_graph_size", emsMetadata.graphSize());
        payload.put("ems_graph_edge_reason", emsMetadata.edgeReason() == null ? "" : emsMetadata.edgeReason());
        payload.put("ems_flow_stage", com.eneik.production.services.EmsFlowStage.labelForRoleTag(roleTag));
        payload.put("ems_defect_work", isDefectWork(wishlist));
        payload.put("ems_defect_weight", defectWeight(wishlist, roleTag, cynefin));
        payload.put("ems_kpi_weight", kpiWeight(wishlist, kano, cynefin, extractedRoles));
        double criticality = criticalityScore(wishlist, roleTag, kano, cynefin, extractedRoles);
        payload.put("ems_criticality_score", criticality);
        payload.put("depends_on", dependsOn != null ? dependsOn.getId().toString() : "");
        payload.set("impact_coefficients", createImpactMatrix(roleTag, extractedRoles));
        task.setPayload(payload);
        // Through the entity rather than into the node directly, so a task has exactly one writer of
        // its own falsifier and the blank case is refused in one place instead of being possible here.
        task.setAcceptanceCriteria(acceptanceCriteriaFor(wishlist));

        task.initializeStatus(TaskStatus.queued);
        task.setCynefinDomain(cynefin);
        task.setSourceWishlistId(wishlist.getId());
        task.setFeatureId(featureService.resolveOrCreateFeatureId(wishlist, project.getId()));
        // 2026-08-04: inherit the immutable lineage from the wishlist that produced this task -
        // resolveOrCreateFeatureId above just stamped it if this is the wishlist's first task.
        task.setOriginFeatureId(wishlist.getOriginFeatureId() != null ? wishlist.getOriginFeatureId() : task.getFeatureId());

        int priority = bottleneckAwarePriorityService.computePriority(wishlist.getTocConstraintRef());
        if (wishlist.getSourceRoleTag() != null && !wishlist.getSourceRoleTag().isBlank()) {
            priority = Math.max(priority, (int) Math.round(criticality * 10.0));
        }
        if ("chaotic".equalsIgnoreCase(cynefin)) {
            priority = 1000;
        }
        task.setPriority(priority);
        task.setDependsOn(dependsOn);

        FileScopeResult fileScopeResult = determineFileScope(project, roleTag, fileScopeSource(wishlist),
                isIntegrationTask, hasIntegrationTask, task.getFeatureId());
        task.setFileScope(fileScopeResult.fileScopeJson());
        if (fileScopeResult.collisionNotes() != null && !fileScopeResult.collisionNotes().isBlank()) {
            task.setDescription(task.getDescription() + "\n\n" + fileScopeResult.collisionNotes());
        }
        // Pass 6.1 (LARGER / CodeNib 0-tok): Attach 1-hop contract skeleton & neighbor closure
        if (!fileScopeResult.namespaceRefusal() && fileScopeResult.finalPaths() != null && !fileScopeResult.finalPaths().isEmpty()) {
            ContractSkeletonExtractor.OneHopContractResult oneHop = extractContractSkeletonForProject(project, fileScopeResult.finalPaths());
            if (oneHop != null && !oneHop.neighborFiles().isEmpty()) {
                payload.set("one_hop_neighbors", objectMapper.valueToTree(oneHop.neighborFiles()));
                if (oneHop.headSha() != null && !oneHop.headSha().isBlank()) {
                    payload.put("contract_skeleton_head_sha", oneHop.headSha());
                }
                if (oneHop.skeletonBlock() != null && !oneHop.skeletonBlock().isBlank()) {
                    task.setDescription(task.getDescription() + "\n\n" + oneHop.skeletonBlock());
                }
            }
        }
        // Pass 6.4 (ReasoningBank + GEPA, 0-tok): Inject at most top-2 verified contrastive capsules (<= 180 tok)
        if (!fileScopeResult.namespaceRefusal() && kaizenService != null) {
            String stackTag = detectStackTagForProject(project, fileScopeResult.finalPaths(), task.getDescription());
            java.util.List<String> inferredDefects = barcanGuardrails != null && barcanGuardrails.inferredDefects() != null
                    ? barcanGuardrails.inferredDefects()
                    : java.util.List.of();
            com.eneik.production.kaizen.service.KaizenService.CapsulePromptBundle capsuleBundle =
                    kaizenService.selectTopCapsulesForTask(project.getId(), stackTag, inferredDefects);
            if (capsuleBundle != null && !capsuleBundle.capsuleIds().isEmpty() && !capsuleBundle.formattedBlock().isBlank()) {
                task.setDescription(task.getDescription() + "\n\n" + capsuleBundle.formattedBlock());
                payload.set("kaizen_capsule_ids", objectMapper.valueToTree(
                        capsuleBundle.capsuleIds().stream().map(UUID::toString).toList()));
                payload.put("kaizen_capsule_tokens", capsuleBundle.estimatedTokens());
                payload.put("kaizen_stack_tag", stackTag);
            }
        }
        if (fileScopeResult.namespaceRefusal()) {
            String statusValue = fileScopeResult.namespaceStatus() == NamespaceAuditStatus.UNKNOWN_NAMESPACE
                    ? "UNKNOWN_PRODUCT_NAMESPACE"
                    : "REFUSED_PRODUCT_NAMESPACE_VIOLATION";
            payload.put("file_scope_status", statusValue);
            payload.set("refused_paths", objectMapper.valueToTree(fileScopeResult.refusedPaths()));

            // Stop task from being queued/dispatched into the factory with an empty or refused scope
            task.setStatus(TaskStatus.blocked);
            task.setJulesDispatchStatus("BLOCKED: file scope refused (" + statusValue + ")");
        } else {
            payload.put("file_scope_status", "VALID");
        }

        TaskEntity saved = taskRepository.save(task);
        recordFileClaims(project, saved, fileScopeResult.finalPaths());
        createdTasks.add(saved);
        return saved;
    }

    private ObjectNode createImpactMatrix(String ownerRole, java.util.Set<String> affectedRoles) {
        ObjectNode matrix = objectMapper.createObjectNode();
        java.util.Set<String> roles = new java.util.HashSet<>(affectedRoles);
        roles.add(ownerRole);

        for (String tag : java.util.List.of("BARCAN-TAG-00", "BARCAN-TAG-01", "BARCAN-TAG-02", "BARCAN-TAG-03",
                "BARCAN-TAG-04", "BARCAN-TAG-05", "BARCAN-TAG-06", "BARCAN-TAG-07",
                "BARCAN-TAG-08", "BARCAN-TAG-09", "BARCAN-TAG-10", "BARCAN-TAG-11", "BARCAN-TAG-12")) {
            double coefficient = 0.1;
            if (tag.equals(ownerRole)) {
                coefficient = 0.9;
            } else if (roles.contains(tag)) {
                coefficient = 0.8;
            }
            matrix.put(tag, coefficient);
        }
        return matrix;
    }

    private java.util.Set<String> extractRoleTags(WishlistEntity wishlist) {
        java.util.Set<String> tags = new java.util.LinkedHashSet<>();
        if (wishlist.getSourceRoleTag() != null && !wishlist.getSourceRoleTag().isBlank()) {
            tags.add(wishlist.getSourceRoleTag().trim());
        }
        String searchArea = (wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getDod() != null ? wishlist.getDod() : "");
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("BARCAN-TAG-\\d{2}").matcher(searchArea);
        while (matcher.find()) {
            tags.add(matcher.group());
        }
        return tags;
    }

    private String taskTitleSource(WishlistEntity wishlist, String atomicGoal) {
        return (sliceTitle(wishlist) + " "
                + (atomicGoal != null ? atomicGoal : "") + " "
                + (wishlist.getJtbd() != null ? wishlist.getJtbd() : "") + " "
                + (wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getAcceptanceCriteria() != null ? wishlist.getAcceptanceCriteria() : "")).trim();
    }

    /**
     * The semantic-duplicate veto's own lookup: a task carrying this key that can still reach done. Only
     * such a task makes a new one redundant. See the call site for the incident this separates it from
     * {@link #findExistingSemanticTask}, which answers a different question (which task did this
     * already-converted wishlist become) and must keep seeing terminal ones.
     */
    java.util.Optional<TaskEntity> findLiveSemanticTask(UUID projectId, String semanticKey) {
        if (semanticKey == null || semanticKey.isBlank()) {
            return java.util.Optional.empty();
        }
        return taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .filter(task -> task.getPayload() != null)
                .filter(task -> semanticKey.equals(task.getPayload().path("ems_semantic_key").asText("")))
                .filter(task -> task.getStatus() != com.eneik.production.models.persistence.TaskStatus.failed)
                .findFirst();
    }

    private java.util.Optional<TaskEntity> findExistingSemanticTask(UUID projectId, String semanticKey) {
        if (semanticKey == null || semanticKey.isBlank()) {
            return java.util.Optional.empty();
        }
        return taskRepository.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .filter(task -> task.getPayload() != null)
                .filter(task -> semanticKey.equals(task.getPayload().path("ems_semantic_key").asText("")))
                .findFirst();
    }

    private String semanticKey(UUID projectId, String roleTag, WishlistEntity wishlist, String atomicGoal) {
        String source = projectId + "|" + roleTag + "|"
                + normalizeSemanticText(wishlist.getJtbd()) + "|"
                + normalizeSemanticText(wishlist.getAcceptanceCriteria()) + "|"
                + normalizeSemanticText(atomicGoal);
        return "ems:" + sha256(source).substring(0, 24);
    }

    private String sha256(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private String normalizeSemanticText(String value) {
        if (value == null) {
            return "";
        }
        return value.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Work sources that exist BECAUSE something is wrong. This is the whole definition of defect work
     * (2026-08-15): the system already declares the kind of every item when it creates it, so the
     * classification reads that declaration instead of guessing at prose.
     *
     * What it replaces: substring matching over content + tocConstraintRef + acceptanceCriteria against
     * "defect", "bug", "blocker", "failure", "failed", "regression", "circuit breaker", "generated
     * artifact" - with a SECOND, different word list in EmsMetricsService.isDefectWork. Measured
     * consequence on test-forty-sixth: 63 of 66 tasks classified as defect work, DPMO 954,545, on a project
     * that merged 22 of 22 with 8 of 8 features complete. Two ways it misfired by construction - a FEATURE
     * named "Self-Service Account Recovery" was defect work by its name, and any acceptance criterion
     * describing error handling contains "failure".
     *
     * That number is consumed, not merely displayed: KaizenService reads dpmo() as the postMetric deciding
     * whether an applied micro-improvement worked, so the improvement engine was judging its own effect by
     * substring matching.
     *
     * philosophical_falsification is deliberately NOT here: this codebase states elsewhere that a
     * philosophical critique is "a genuinely NEW capability, not a narrow corrective follow-up". Counting
     * new capability as defect work would invert the metric's meaning. onboarding_finding is likewise
     * excluded - it describes a brownfield repository's pre-existing state, which is discovery, not rework.
     */
    private static final java.util.Set<WishlistSource> DEFECT_CLASS_SOURCES = java.util.EnumSet.of(
            WishlistSource.role_mismatch_followup,
            WishlistSource.chaotic_debt,
            WishlistSource.self_falsification,
            WishlistSource.coverage_gap,
            WishlistSource.closeout_abandoned,
            WishlistSource.gemini_observer,
            WishlistSource.runtime_observability_gap,
            WishlistSource.design_system_falsification,
            WishlistSource.design_review_concern_pattern,
            WishlistSource.dockerfile_missing_build_stage,
            WishlistSource.frontend_not_deployed,
            WishlistSource.product_not_launchable);

    private boolean isDefectWork(WishlistEntity wishlist) {
        if (isRecoveryWork(wishlist)) {
            return true;
        }
        return wishlist.getSource() != null && DEFECT_CLASS_SOURCES.contains(wishlist.getSource());
    }

    private double defectWeight(WishlistEntity wishlist, String roleTag, String cynefin) {
        double weight = isDefectWork(wishlist) ? 1.0 : 0.0;
        if ("BARCAN-TAG-06".equals(roleTag) || "BARCAN-TAG-00".equals(roleTag)) {
            weight += 0.25;
        }
        if ("chaotic".equalsIgnoreCase(cynefin) || "complex".equalsIgnoreCase(cynefin)) {
            weight += 0.25;
        }
        return round(Math.min(1.5, weight));
    }

    private double kpiWeight(WishlistEntity wishlist, String kano, String cynefin, java.util.Set<String> extractedRoles) {
        double weight = switch (kano == null ? "" : kano.toLowerCase(java.util.Locale.ROOT)) {
            case "must-be", "mustbe" -> 1.25;
            case "performance", "one-dimensional" -> 1.1;
            case "attractive" -> 0.9;
            default -> 1.0;
        };
        if (extractedRoles.size() > 1) {
            weight = Math.max(weight, 1.5);
        }
        if ("complex".equalsIgnoreCase(cynefin)) {
            weight += 0.15;
        } else if ("chaotic".equalsIgnoreCase(cynefin)) {
            weight += 0.35;
        }
        if (isDefectWork(wishlist)) {
            weight += 0.2;
        }
        if (wishlist.getSourceRoleTag() != null && !wishlist.getSourceRoleTag().isBlank()) {
            weight += doctrinePressure(wishlist.getSourceRoleTag());
        }
        return round(weight);
    }

    private double criticalityScore(WishlistEntity wishlist, String roleTag, String kano, String cynefin, java.util.Set<String> extractedRoles) {
        double score = kpiWeight(wishlist, kano, cynefin, extractedRoles) * 10.0;
        score += defectWeight(wishlist, roleTag, cynefin) * 5.0;
        if ("BARCAN-TAG-00".equals(roleTag) || "BARCAN-TAG-06".equals(roleTag) || "BARCAN-TAG-07".equals(roleTag)) {
            score += 2.0;
        }
        if (wishlist.getSourceRoleTag() != null && !wishlist.getSourceRoleTag().isBlank()) {
            score += doctrinePressure(wishlist.getSourceRoleTag()) * 8.0;
        }
        if (extractedRoles.size() > 1) {
            score += 10.0;
        }
        return round(score);
    }

    private double doctrinePressure(String sourceRoleTag) {
        if (sourceRoleTag == null) {
            return 0.0;
        }
        if (sourceRoleTag.contains(",")) {
            double maxPressure = 0.0;
            for (String tag : sourceRoleTag.split(",")) {
                maxPressure = Math.max(maxPressure, singleDoctrinePressure(tag.trim()));
            }
            return maxPressure;
        }
        return singleDoctrinePressure(sourceRoleTag);
    }

    private double singleDoctrinePressure(String sourceRoleTag) {
        return switch (sourceRoleTag) {
            case "BARCAN-TAG-00", "BARCAN-TAG-01", "BARCAN-TAG-02", "BARCAN-TAG-05",
                    "BARCAN-TAG-06", "BARCAN-TAG-07", "BARCAN-TAG-08", "BARCAN-TAG-10" -> 0.25;
            case "BARCAN-TAG-09" -> 0.20;
            case "BARCAN-TAG-03", "BARCAN-TAG-04", "BARCAN-TAG-11", "BARCAN-TAG-12" -> 0.15;
            default -> 0.10;
        };
    }

    private double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private record EmsTaskMetadata(
            String semanticKey,
            String graphKey,
            int graphOrder,
            int graphSize,
            String edgeReason
    ) {}

    private FileScopeResult determineFileScope(ProjectEntity project, String roleTag, String wishContent,
                                                boolean isIntegrationTask, boolean hasIntegrationTask, UUID featureId) {
        java.util.List<String> paths = new java.util.ArrayList<>();

        // 1. If this is the integration task (isIntegrationTask) OR if it is Frontend (TAG-11) and there is no integration task,
        // we add all hotspot files of the project.
        if (isIntegrationTask || ("BARCAN-TAG-11".equals(roleTag) && !hasIntegrationTask)) {
            try {
                java.util.List<com.eneik.production.models.persistence.ProjectHotspotFileEntity> hotspots = projectHotspotFileRepository.findByProjectId(project.getId());
                for (com.eneik.production.models.persistence.ProjectHotspotFileEntity hotspot : hotspots) {
                    paths.add(hotspot.getFilePath());
                }
            } catch (Exception e) {
                // ignore
            }
        }

        // 2. Search existing files in workspace matching keywords
        String workspacePath = project.getWorkspacePath();
        java.io.File workspaceDir = null;
        if (workspacePath != null && !workspacePath.trim().isEmpty()) {
            workspaceDir = new java.io.File(workspacePath);
            if (!workspaceDir.exists()) {
                workspaceDir = null;
            }
        }
        // 2. Zero-token Actualist Repository File Index (Ruth Barcan Marcus, BARCAN-TAG-01_ACTUALIST-OBJECT):
        // Never scan ambient factory CWD; index only the project's own workspace or bare git mirror.
        // Supports bilingual RU/EN stems and selects real existing files instead of inventing NewFeatureService.java.
        java.util.Set<String> bilingualKeywords = ActualistRepoFileIndex.extractBilingualKeywords(wishContent);
        java.util.List<String> allRepoFiles = new java.util.ArrayList<>();
        if (workspaceDir != null && workspaceDir.exists()) {
            allRepoFiles.addAll(ActualistRepoFileIndex.indexWorkspaceFiles(workspaceDir));
        } else {
            allRepoFiles.addAll(listBareMirrorFiles(project));
        }

        java.util.List<String> relevantPaths = ActualistRepoFileIndex.selectActualFilesForRole(
                allRepoFiles, bilingualKeywords, rel -> isRelevantForRole(roleTag, rel));

        // Add found real repository paths
        paths.addAll(relevantPaths);

        // 3. Only when the repository has NO actual files for this role yet (genuinely empty greenfield),
        // derive a domain-neutral path (zero Chess/Board hardcodes, deterministic Cyrillic transliteration).
        if (relevantPaths.isEmpty()) {
            String featureName = getFeatureName(wishContent);

            // Detect stack based on workspace contents and project configuration
            boolean isNextJsOrReact = isNextJsConfigured(project);
            boolean isPythonProject = isPythonConfigured(project, allRepoFiles);

            if (isPythonProject) {
                String slug = featureName.toLowerCase(java.util.Locale.ROOT);
                if ("BARCAN-TAG-01".equals(roleTag)) {
                    paths.add("docs/architecture/" + slug + ".md");
                } else if ("BARCAN-TAG-02".equals(roleTag) || "BARCAN-TAG-04".equals(roleTag)) {
                    paths.add("src/" + slug + ".py");
                } else if ("BARCAN-TAG-06".equals(roleTag)) {
                    paths.add("tests/test_" + slug + ".py");
                } else if ("BARCAN-TAG-08".equals(roleTag)) {
                    paths.add("migrations/" + slug + ".sql");
                } else if ("BARCAN-TAG-05".equals(roleTag)) {
                    paths.add("Dockerfile");
                    paths.add(".github/workflows/ci.yml");
                } else if ("BARCAN-TAG-12".equals(roleTag)) {
                    paths.add("docs/contracts/" + slug + ".openapi.yaml");
                } else {
                    paths.add("docs/" + slug + ".md");
                }
            } else if (isNextJsOrReact) {
                // Next.js/React structure fallback
                if ("BARCAN-TAG-01".equals(roleTag)) {
                    paths.add("docs/architecture/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".md");
                } else if ("BARCAN-TAG-02".equals(roleTag)) { // Backend
                    paths.add("src/app/api/" + featureName.toLowerCase(java.util.Locale.ROOT) + "/route.ts");
                    paths.add("prisma/schema.prisma");
                } else if ("BARCAN-TAG-03".equals(roleTag)) { // Design
                    paths.add("src/components/" + featureName + ".tsx");
                    paths.add("src/app/globals.css");
                } else if ("BARCAN-TAG-04".equals(roleTag)) {
                    paths.add("src/lib/ai/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".ts");
                } else if ("BARCAN-TAG-11".equals(roleTag)) { // Frontend
                    paths.add("src/app/" + featureName.toLowerCase(java.util.Locale.ROOT) + "/page.tsx");
                    paths.add("src/components/" + featureName + ".tsx");
                } else if ("BARCAN-TAG-05".equals(roleTag)) {
                    paths.add("Dockerfile");
                    paths.add(".github/workflows/ci.yml");
                } else if ("BARCAN-TAG-06".equals(roleTag)) { // QA
                    paths.add("src/__tests__/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".test.ts");
                } else if ("BARCAN-TAG-07".equals(roleTag)) {
                    paths.add("src/lib/security/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".ts");
                } else if ("BARCAN-TAG-08".equals(roleTag)) {
                    paths.add("prisma/schema.prisma");
                    paths.add("src/lib/data/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".ts");
                } else if ("BARCAN-TAG-00".equals(roleTag)) { // Code Guardian / Integration Task
                    paths.add("docs/architecture/adr-002-runtime-contract.md");
                    paths.add("docker-compose.yml");
                    paths.add("Dockerfile");
                    paths.add("package.json");
                } else if ("BARCAN-TAG-09".equals(roleTag)) {
                    paths.add("docs/delivery/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".md");
                } else if ("BARCAN-TAG-10".equals(roleTag)) {
                    paths.add("docs/compliance/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".md");
                } else if ("BARCAN-TAG-12".equals(roleTag)) {
                    paths.add("docs/contracts/" + featureName.toLowerCase(java.util.Locale.ROOT) + ".openapi.yaml");
                }
            } else {
                // Java structure fallback: strictly bound to product's own namespace and domain-neutral names
                String productNamespace = resolveEffectiveProductNamespace(project);
                String productPkgDir = (productNamespace != null && !productNamespace.isBlank())
                        ? productNamespace.trim().replace('.', '/')
                        : null;
                boolean hasFlyway = isFlywayConfigured(project);

                if ("BARCAN-TAG-01".equals(roleTag)) {
                    paths.add("docs/architecture/" + featureName + ".md");
                } else if ("BARCAN-TAG-02".equals(roleTag)) { // Backend
                    if (productPkgDir != null) {
                        paths.add("src/main/java/" + productPkgDir + "/services/" + featureName + "Service.java");
                    }
                } else if ("BARCAN-TAG-03".equals(roleTag)) { // Design
                    paths.add("frontend/src/components/" + featureName + ".svelte");
                } else if ("BARCAN-TAG-04".equals(roleTag)) {
                    if (productPkgDir != null) {
                        paths.add("src/main/java/" + productPkgDir + "/services/" + featureName + "AiService.java");
                    }
                    paths.add("src/models/ml/" + featureName + "Model.py");
                } else if ("BARCAN-TAG-11".equals(roleTag)) { // Frontend
                    paths.add("frontend/src/components/" + featureName + ".svelte");
                } else if ("BARCAN-TAG-05".equals(roleTag)) {
                    paths.add("Dockerfile.backend");
                    paths.add("docker-compose.yml");
                    paths.add(".github/workflows/ci.yml");
                } else if ("BARCAN-TAG-06".equals(roleTag)) { // QA
                    if (productPkgDir != null) {
                        paths.add("src/test/java/" + productPkgDir + "/services/" + featureName + "ServiceTest.java");
                    }
                } else if ("BARCAN-TAG-07".equals(roleTag)) {
                    if (productPkgDir != null) {
                        paths.add("src/main/java/" + productPkgDir + "/services/security/" + featureName + "SecurityService.java");
                    }
                } else if ("BARCAN-TAG-08".equals(roleTag)) {
                    if (hasFlyway) {
                        paths.add("src/main/resources/db/migration/V_NEXT__" + featureName.toLowerCase(java.util.Locale.ROOT) + ".sql");
                    }
                    if (productPkgDir != null) {
                        paths.add("src/main/java/" + productPkgDir + "/models/persistence/" + featureName + "Entity.java");
                    }
                } else if ("BARCAN-TAG-00".equals(roleTag)) { // Code Guardian / Integration Task
                    paths.add("docs/architecture/adr-002-runtime-contract.md");
                    paths.add("docker-compose.yml");
                    paths.add("Dockerfile");
                    paths.add("pom.xml");
                    paths.add("src/main/resources/application.properties");
                } else if ("BARCAN-TAG-09".equals(roleTag)) {
                    paths.add("docs/delivery/" + featureName + ".md");
                } else if ("BARCAN-TAG-10".equals(roleTag)) {
                    paths.add("docs/compliance/" + featureName + ".md");
                } else if ("BARCAN-TAG-12".equals(roleTag)) {
                    paths.add("docs/contracts/" + featureName + ".openapi.yaml");
                }
            }
        }

        // Deduplicate paths and strictly enforce file scope boundaries based on role relevance
        java.util.List<String> deduped = new java.util.ArrayList<>();
        for (String p : paths) {
            if ("BARCAN-TAG-00".equals(roleTag) || "BARCAN-TAG-01".equals(roleTag)
                    || "BARCAN-TAG-05".equals(roleTag) || "BARCAN-TAG-09".equals(roleTag)
                    || "BARCAN-TAG-10".equals(roleTag) || isRelevantForRole(roleTag, p)) {
                if (!deduped.contains(p)) {
                    deduped.add(p);
                }
            }
        }

        CollisionGuardResult guarded = applyCrossEpicCollisionGuard(project, featureId, roleTag, deduped);

        try {
            return new FileScopeResult(
                    objectMapper.writeValueAsString(guarded.paths()),
                    guarded.collisionNotes(),
                    guarded.paths(),
                    guarded.namespaceRefusal(),
                    guarded.refusedPaths(),
                    guarded.namespaceStatus()
            );
        } catch (Exception e) {
            return new FileScopeResult("[]", null, java.util.List.of(), false, java.util.List.of(), NamespaceAuditStatus.ADMISSIBLE);
        }
    }

    public record FileScopeResult(
            String fileScopeJson,
            String collisionNotes,
            java.util.List<String> finalPaths,
            boolean namespaceRefusal,
            java.util.List<String> refusedPaths,
            NamespaceAuditStatus namespaceStatus
    ) {
        public FileScopeResult(String fileScopeJson, String collisionNotes, java.util.List<String> finalPaths,
                               boolean namespaceRefusal, java.util.List<String> refusedPaths) {
            this(fileScopeJson, collisionNotes, finalPaths, namespaceRefusal, refusedPaths,
                    namespaceRefusal ? NamespaceAuditStatus.VIOLATION : NamespaceAuditStatus.ADMISSIBLE);
        }
    }

    public record CollisionGuardResult(
            java.util.List<String> paths,
            String collisionNotes,
            boolean namespaceRefusal,
            java.util.List<String> refusedPaths,
            NamespaceAuditStatus namespaceStatus
    ) {
        public CollisionGuardResult(java.util.List<String> paths, String collisionNotes,
                                    boolean namespaceRefusal, java.util.List<String> refusedPaths) {
            this(paths, collisionNotes, namespaceRefusal, refusedPaths,
                    namespaceRefusal ? NamespaceAuditStatus.VIOLATION : NamespaceAuditStatus.ADMISSIBLE);
        }
    }

    CollisionGuardResult applyCrossEpicCollisionGuardForTest(ProjectEntity project, UUID featureId,
                                                            String roleTag, java.util.List<String> predictedPaths) {
        return applyCrossEpicCollisionGuard(project, featureId, roleTag, predictedPaths);
    }

    FileScopeResult determineFileScopeForTest(ProjectEntity project, String roleTag, String wishContent,
                                             boolean isIntegrationTask, boolean hasIntegrationTask, UUID featureId) {
        return determineFileScope(project, roleTag, wishContent, isIntegrationTask, hasIntegrationTask, featureId);
    }

    private CollisionGuardResult applyCrossEpicCollisionGuard(ProjectEntity project, UUID featureId,
                                                               String roleTag, java.util.List<String> predictedPaths) {
        if ("BARCAN-TAG-00".equals(roleTag) || predictedPaths.isEmpty()) {
            return new CollisionGuardResult(predictedPaths, null, false, java.util.List.of(), NamespaceAuditStatus.ADMISSIBLE);
        }

        // Law 26 (product namespace & stack lock - INDEXICAL_CONTEXT_LOCK / D006):
        // Paths outside the product's own namespace or stack are refused BEFORE the collision ledger.
        // A foreign path names nothing legitimate in this repository and cannot be reconciled as a collision.
        NamespaceAuditResult auditResult = auditPathsAgainstNamespace(project, predictedPaths);
        java.util.List<String> foreignPaths = auditResult.offendingPaths();
        java.util.List<String> admissiblePaths = predictedPaths;
        String namespaceNote = null;
        boolean namespaceRefusal = false;
        NamespaceAuditStatus namespaceStatus = auditResult.status();

        if (auditResult.status() != NamespaceAuditStatus.ADMISSIBLE) {
            admissiblePaths = new java.util.ArrayList<>(predictedPaths);
            admissiblePaths.removeAll(foreignPaths);
            String prodNs = project != null ? project.resolveProductNamespace() : null;
            boolean isUnknown = auditResult.status() == NamespaceAuditStatus.UNKNOWN_NAMESPACE;
            String defectType = isUnknown ? "UNKNOWN_PRODUCT_NAMESPACE" : "PRODUCT_NAMESPACE_VIOLATION";
            String notePrefix = isUnknown ? "PRODUCT NAMESPACE UNKNOWN" : "PRODUCT NAMESPACE REFUSAL";

            log.warn("Law 26 (product namespace) for project {}: featureId={} roleTag={} status={} paths={} - refused before the collision ledger. {}",
                    project != null ? project.getId() : null, featureId, roleTag, auditResult.status(), foreignPaths, auditResult.reason());
            namespaceNote = notePrefix + ": " + auditResult.reason();
            namespaceRefusal = true;

            // Surface the violation externally via DefectJournal (INDEXICAL_CONTEXT_LOCK, D006)
            if (defectJournalService != null && project != null) {
                try {
                    defectJournalService.recordDefect(
                            project.getId(),
                            featureId,
                            6, // Pattern 6 in ENGINEERING_INVARIANTS_CHARTER: INDEXICAL_CONTEXT_LOCK (D006)
                            "CRITICAL",
                            "COMPILER",
                            "TechnicalLeadCompiler",
                            defectType,
                            notePrefix + " (role " + roleTag + "): " + auditResult.reason(),
                            (double) foreignPaths.size()
                    );
                } catch (Exception e) {
                    log.error("Failed to record namespace defect in DefectJournal", e);
                }
            }

            if (admissiblePaths.isEmpty()) {
                return new CollisionGuardResult(admissiblePaths, namespaceNote, namespaceRefusal, foreignPaths, namespaceStatus);
            }
        }

        java.util.List<com.eneik.production.models.persistence.ProjectFileClaimEntity> existingClaims =
                projectFileClaimRepository.findByProjectIdAndFilePathIn(project.getId(), admissiblePaths);

        java.util.List<String> narrowed = new java.util.ArrayList<>(admissiblePaths);
        java.util.List<String> collidingPaths = new java.util.ArrayList<>();
        for (com.eneik.production.models.persistence.ProjectFileClaimEntity claim : existingClaims) {
            boolean sameEpic = featureId != null && featureId.equals(claim.getFeatureId());
            if (sameEpic) {
                continue;
            }
            if (claim.getTaskId() != null) {
                TaskEntity owner = taskRepository.findById(claim.getTaskId()).orElse(null);
                if (owner != null && owner.getStatus() == TaskStatus.failed) {
                    continue;
                }
            }
            if (narrowed.size() > 1 && narrowed.contains(claim.getFilePath())) {
                narrowed.remove(claim.getFilePath());
            }
            if (!collidingPaths.contains(claim.getFilePath())) {
                collidingPaths.add(claim.getFilePath());
            }
        }

        if (collidingPaths.isEmpty()) {
            return new CollisionGuardResult(narrowed, namespaceNote, namespaceRefusal, foreignPaths, namespaceStatus);
        }

        log.info("Cross-epic file collision guard for project {}: featureId={} roleTag={} stripped {} from predicted fileScope",
                project.getId(), featureId, roleTag, collidingPaths);
        String note = "CROSS-EPIC RESOURCE GUARD: " + String.join(", ", collidingPaths)
                + " already exist and are owned by other work in this project - do not recreate or rewrite "
                + "them. Add your own new file(s) for this slice's functionality instead.";
        String finalNotes = namespaceNote == null ? note : namespaceNote + "\n\n" + note;
        return new CollisionGuardResult(narrowed, finalNotes, namespaceRefusal, foreignPaths, namespaceStatus);
    }

    private void recordFileClaims(ProjectEntity project, TaskEntity savedTask, java.util.List<String> fileScopePaths) {
        for (String path : fileScopePaths) {
            com.eneik.production.models.persistence.ProjectFileClaimEntity claim =
                    new com.eneik.production.models.persistence.ProjectFileClaimEntity();
            claim.setProjectId(project.getId());
            claim.setFilePath(path);
            claim.setTaskId(savedTask.getId());
            claim.setFeatureId(savedTask.getFeatureId());
            claim.setClaimedAt(Instant.now());
            projectFileClaimRepository.save(claim);
        }
    }

    private void findFilesWithName(java.io.File dir, java.util.List<String> keywords, java.util.List<java.io.File> foundFiles) {
        java.io.File[] files = dir.listFiles();
        if (files == null) return;
        for (java.io.File file : files) {
            String name = file.getName();
            if (file.isDirectory()) {
                // .m2-cache (2026-08-06, discovered live while diagnosing a 40+ minute test hang: a full
                // local Maven repository cache checked into this project's own root, thousands of jar/pom
                // files across a deep groupId/artifactId/version tree) is build tooling, never real project
                // source - same reasoning as .git/node_modules/target/bin.
                if (name.equals(".git") || name.equals("node_modules") || name.equals("target") || name.equals("bin")
                        || name.equals("project-workspaces") || name.equals(".m2-cache")) {
                    continue;
                }
                findFilesWithName(file, keywords, foundFiles);
            } else {
                String lowerName = name.toLowerCase(java.util.Locale.ROOT);
                for (String kw : keywords) {
                    if (keywordMatches(lowerName, kw)) {
                        foundFiles.add(file);
                        break;
                    }
                }
            }
        }
    }

    private boolean keywordMatches(String lowerName, String kw) {
        if (!lowerName.contains(kw)) {
            return false;
        }
        if ("board".equals(kw) && lowerName.contains("dashboard")) {
            int index = 0;
            while ((index = lowerName.indexOf("board", index)) != -1) {
                if (index < 4 || !lowerName.substring(index - 4, index).equals("dash")) {
                    return true;
                }
                index += 5;
            }
            return false;
        }
        return true;
    }

    private String getRelativePath(java.io.File base, java.io.File file) {
        String basePath = base.getAbsolutePath().replace("\\", "/");
        String filePath = file.getAbsolutePath().replace("\\", "/");
        if (filePath.startsWith(basePath)) {
            String rel = filePath.substring(basePath.length());
            if (rel.startsWith("/")) {
                rel = rel.substring(1);
            }
            return rel;
        }
        return filePath;
    }

    private boolean isRelevantForRole(String roleTag, String relPath) {
        String lower = relPath.toLowerCase(java.util.Locale.ROOT);

        // Exclude lock files, configs, and ignore files from regular role assignment
        if (lower.endsWith("-lock.json") || lower.endsWith("package-lock.json") || lower.endsWith("pnpm-lock.yaml") ||
            lower.endsWith(".gitignore") || lower.endsWith(".env.example") || lower.endsWith(".npmrc")) {
            return false;
        }

        if ("BARCAN-TAG-01".equals(roleTag)) {
            return lower.endsWith(".md") || lower.contains("architecture") || lower.contains("adr");
        } else if ("BARCAN-TAG-02".equals(roleTag)) { // Backend
            // For Java Spring Boot
            if (lower.endsWith(".java") && !lower.contains("/test/")) {
                return true;
            }
            // For Node.js / Next.js / FastAPI
            if ((lower.contains("api/") || lower.contains("/api") || lower.contains("server") || lower.endsWith(".prisma") || lower.endsWith(".py")) &&
                !lower.contains("test") && !lower.endsWith(".svelte") && !lower.endsWith(".css")) {
                return true;
            }
            return false;
        } else if ("BARCAN-TAG-03".equals(roleTag)) { // Design
            // Design resources: css, icons, mockups, svelte/tsx/jsx (only layout components)
            return (lower.endsWith(".svelte") || lower.endsWith(".css") || lower.endsWith(".png") || lower.endsWith(".svg") || lower.endsWith(".html") || lower.contains("design/")) && !lower.contains("test");
        } else if ("BARCAN-TAG-04".equals(roleTag)) { // AI/ML
            return lower.contains("ai") || lower.contains("ml") || lower.contains("model")
                    || lower.contains("prompt") || lower.endsWith(".py");
        } else if ("BARCAN-TAG-11".equals(roleTag)) { // Frontend
            // React, Svelte, Next.js page layouts
            if (lower.contains("test") || lower.contains("/api/") || lower.endsWith(".prisma") || lower.endsWith(".py")) {
                return false;
            }
            return lower.endsWith(".svelte") || lower.endsWith(".js") || lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".jsx") || lower.endsWith(".css") || lower.endsWith(".html");
        } else if ("BARCAN-TAG-05".equals(roleTag)) { // DevOps
            return lower.contains("docker") || lower.contains(".github/workflows") || lower.contains("compose")
                    || lower.contains("build") || lower.endsWith(".yml") || lower.endsWith(".yaml");
        } else if ("BARCAN-TAG-06".equals(roleTag)) { // QA
            return lower.contains("test") || lower.contains("/tests/") || lower.endsWith(".test.ts") || lower.endsWith(".test.js");
        } else if ("BARCAN-TAG-07".equals(roleTag)) { // Security
            return lower.contains("security") || lower.contains("auth") || lower.contains("credential")
                    || lower.contains("permission") || lower.contains("config");
        } else if ("BARCAN-TAG-08".equals(roleTag)) { // Data
            return lower.contains("migration") || lower.contains("schema") || lower.contains("entity")
                    || lower.contains("repository") || lower.endsWith(".sql") || lower.endsWith(".prisma");
        } else if ("BARCAN-TAG-09".equals(roleTag)) { // Delivery management
            return lower.endsWith(".md") || lower.contains("delivery") || lower.contains("plan");
        } else if ("BARCAN-TAG-10".equals(roleTag)) { // Compliance
            return lower.endsWith(".md") || lower.contains("compliance") || lower.contains("legal")
                    || lower.contains("policy");
        } else if ("BARCAN-TAG-12".equals(roleTag)) { // API contract
            return lower.contains("contract") || lower.contains("openapi") || lower.contains("swagger")
                    || lower.endsWith(".yaml") || lower.endsWith(".yml");
        }
        return false;
    }

    private static boolean isPythonConfigured(ProjectEntity project, java.util.List<String> repoFiles) {
        if (repoFiles != null) {
            for (String f : repoFiles) {
                if ("pyproject.toml".equals(f) || "requirements.txt".equals(f) || "setup.py".equals(f)) {
                    return true;
                }
            }
        }
        if (project != null && project.getWorkspacePath() != null && !project.getWorkspacePath().isBlank()) {
            java.io.File ws = new java.io.File(project.getWorkspacePath());
            if (ws.isDirectory()) {
                return new java.io.File(ws, "pyproject.toml").exists()
                        || new java.io.File(ws, "requirements.txt").exists();
            }
        }
        return false;
    }

    private String getFeatureName(String wishContent) {
        return ActualistRepoFileIndex.deriveNeutralFeatureIdentifier(wishContent);
    }

    private String executionNotesForRole(String roleTag) {
        String common = "- Treat the task description, JTBD, Acceptance Criteria, DoD, and file scope as the source of truth.\n"
                + "- Proceed with the smallest safe implementation assumption when details are ambiguous; document assumptions in the PR summary instead of waiting.\n"
                + "- Ask a blocker question only for a concrete contradiction, security risk, or data-loss risk.\n"
                + "- Keep the Jules session short: one atomic result, one branch, one PR, preferably no more than two tightly related source areas.\n"
                + "- Do not expand into new features, broad architecture rewrites, or extra verification work; write remaining slices as follow-up wishlist notes.\n"
                + "- Keep generated local artifacts, reports, screenshots, trace zips, node_modules, and environment files out of the commit.";

        if ("BARCAN-TAG-06".equals(roleTag)) {
            return common + "\n"
                    + "- QA default for business logic verification: use the listed Acceptance Criteria and DoD; continue deepening verification unless a specific contradiction is found.\n"
                    + "- Maintain the intended test pyramid as closely as the codebase allows; prefer unit tests for pure logic, integration tests for API/data flows, and E2E tests for the critical user journeys.\n"
                    + "- Do not commit playwright-report, test-results, trace archives, screenshots, or coverage artifacts.";
        }
        if ("BARCAN-TAG-00".equals(roleTag)) {
            return common + "\n"
                    + "- Integration default: reconcile the implemented pieces into a working branch, remove accidental generated artifacts, and verify build/test commands before opening the PR.";
        }
        return common;
    }

    private String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return s.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + s.substring(1);
    }

    @Transactional
    public void stopGeneration(UUID projectId) {
        ProjectGenerationStateEntity state = projectGenerationStateRepository.findById(projectId)
                .orElseGet(() -> {
                    ProjectGenerationStateEntity newState = new ProjectGenerationStateEntity();
                    newState.setProjectId(projectId);
                    return newState;
                });

        state.setGenerationStopped(true);
        state.setStoppedAt(Instant.now());
        projectGenerationStateRepository.save(state);
    }

    public static java.util.List<String> validateDefinitionOfReady(WishlistEntity w) {
        java.util.List<String> errors = new java.util.ArrayList<>();

        // Step 1 - Bottleneck Check (TOC)
        if (w.getTocConstraintRef() == null || w.getTocConstraintRef().trim().isEmpty()) {
            errors.add("Step 1 failed: missing bottleneck reference (toc_constraint_ref)");
        }

        // Step 2 - Lean Classification
        if (w.getLeanValue() == null || w.getLeanValue() == LeanValue.undetermined) {
            errors.add("Step 2 failed: lean_value is missing or undetermined");
        } else if (w.getLeanValue() == LeanValue.waste) {
            errors.add("Step 2 failed: lean_value cannot be 'waste'");
        }

        // Step 3 - JTBD
        if (w.getJtbd() == null || w.getJtbd().trim().isEmpty()) {
            errors.add("Step 3 failed: jtbd is missing");
        }

        // Step 4 - Six Sigma Metric
        if (w.getSixSigmaMetric() == null || w.getSixSigmaMetric().trim().isEmpty()) {
            errors.add("Step 4 failed: six_sigma_metric is missing");
        }

        // Step 5 - Role-Grounded DoD
        String dod = w.getDod();
        if (dod == null || dod.trim().isEmpty()) {
            errors.add("Step 5 failed: DoD is missing");
        } else if (!dod.matches(".*BARCAN-TAG-\\d{2}.*")) {
            errors.add("Step 5 failed: DoD does not reference role refusal criteria (BARCAN-TAG-XX)");
        } else {
            // Step 6 - Design System Reference for UI/design tasks
            if (dod.contains("BARCAN-TAG-03") || dod.contains("BARCAN-TAG-11")) {
                boolean hasDesignSystemRef = dod.contains("docs/DESIGN_SYSTEM.md");
                boolean hasPendingRef = dod.contains("pending: design system not yet defined");

                if (!hasDesignSystemRef && !hasPendingRef) {
                    errors.add("Step 6 failed: UI task DoD must reference docs/DESIGN_SYSTEM.md or pending fallback");
                }
            }
        }

        // Step 7 - Acceptance Criteria
        if (w.getAcceptanceCriteria() == null || w.getAcceptanceCriteria().trim().isEmpty()) {
            errors.add("Step 7 failed: acceptance_criteria is missing");
        }

        return errors;
    }

    private LineageEnvelope buildLineageEnvelope(ProjectEntity project, WishlistEntity wishlist) {
        UUID rootId = wishlist.getOriginWishlistId() != null ? wishlist.getOriginWishlistId() : wishlist.getId();
        String rawRootBrief = wishlist.getContent();
        String rootConstraint = null;
        if (wishlist.getOriginWishlistId() != null) {
            var rootOpt = wishlistRepository.findById(wishlist.getOriginWishlistId());
            if (rootOpt.isPresent()) {
                WishlistEntity root = rootOpt.get();
                if (root.getContent() != null && !root.getContent().isBlank()) {
                    rawRootBrief = root.getContent();
                }
                rootConstraint = root.getTocConstraintRef();
            }
        }
        String preservedConstraint = LineageEnvelope.preserveConstraintRef(
                rootConstraint, wishlist.getTocConstraintRef(), wishlist.getTocConstraintRef());
        return LineageEnvelope.of(
                rootId,
                wishlist.getId(),
                rawRootBrief,
                preservedConstraint,
                project != null ? project.getSlug() : ""
        );
    }

    private com.eneik.production.services.philosophy.BarcanMarcusPatternEngine.BarcanGuardrailBundle resolveBarcanGuardrails(
            String roleTag, WishlistEntity wishlist, LineageEnvelope lineageEnvelope) {
        if (barcanPatternEngine == null) {
            return null;
        }
        String query = (lineageEnvelope != null ? lineageEnvelope.rawOperatorBrief() : "") + " "
                + defaultText(wishlist.getJtbd(), "") + " "
                + defaultText(wishlist.getAcceptanceCriteria(), "");
        return barcanPatternEngine.lookup(roleTag, query, 3);
    }

    private String buildTaskDescription(WishlistEntity wishlist, String roleTag, String atomicGoal,
                                        String dod, String kano, String cynefin,
                                        FlywayVersionReservation flywayCache,
                                        LineageEnvelope lineageEnvelope,
                                        com.eneik.production.services.philosophy.BarcanMarcusPatternEngine.BarcanGuardrailBundle barcanGuardrails) {
        String jtbd = englishMetadata(wishlist.getJtbd(), fallbackJtbd(wishlist));
        String acceptanceCriteria = acceptanceCriteriaFor(wishlist);

        java.util.Set<String> extractedRoles = extractRoleTags(wishlist);
        if (extractedRoles.isEmpty() && roleTag != null) {
            extractedRoles.add(roleTag);
        }
        String joinedRoles = String.join(", ", extractedRoles);

        StringBuilder sb = new StringBuilder();
        sb.append("Role: ").append(roleTag).append(" - ").append(roleLabel(roleTag)).append("\n");
        sb.append("Source Roles: ").append(joinedRoles).append("\n");
        sb.append("Slice: ").append(sliceTitle(wishlist)).append("\n");
        sb.append("Atomic Goal: ").append(atomicGoal).append("\n");
        sb.append("Kano: ").append(kano).append("\n");
        sb.append("Cynefin: ").append(cynefin).append("\n");
        sb.append("JTBD: ").append(jtbd).append("\n\n");
        if (lineageEnvelope != null) {
            sb.append(lineageEnvelope.formatForTaskDescription()).append("\n");
        }
        if (barcanGuardrails != null) {
            String guardText = barcanGuardrails.formatForPrompt();
            if (!guardText.isBlank()) {
                sb.append(guardText).append("\n");
            }
        }
        if (wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.role_mismatch_followup) {
            sb.append("Operational Trigger: ")
                    .append(englishMetadata(wishlist.getContent(), "Circuit-breaker recovery for a previous Jules session."))
                    .append("\n\n");
        }
        String originalBrief = buildGroundedOriginalBrief(wishlist, roleTag, jtbd, acceptanceCriteria);
        if (originalBrief != null && !originalBrief.isBlank()) {
            sb.append("Original Brief (relevant excerpt(s), may be in any language - read and understand it\n")
                    .append("yourself, do not rely only on the JTBD/Acceptance Criteria above if they look generic):\n")
                    .append(compactLines(originalBrief, RAW_BRIEF_FALLBACK_MAX_CHARS))
                    .append("\n\n");
        }
        java.util.Optional<String> reservedVersion = reserveNextFlywayVersion(wishlist.getProjectId(), flywayCache);
        if (reservedVersion.isPresent()) {
            sb.append(buildMandatoryFlywayInstruction(reservedVersion.get())).append("\n\n");
        }
        sb.append("Definition of Done:\n");
        sb.append("- ").append(dod).append("\n");
        sb.append("- One branch and one PR are opened for this role only.\n");
        sb.append("- The PR summary includes the exact verification command and result.\n\n");
        // Pass 2: preserve full acceptance criteria without 900-char truncation
        sb.append("Acceptance Criteria:\n").append(compactLines(acceptanceCriteria, 4_000)).append("\n\n");
        sb.append("Boundaries:\n");
        sb.append("- Write a clear PR title and summary describing what you actually built and how it satisfies the Lineage Envelope / Original Brief.\n");
        sb.append("- Do not implement adjacent slices or other roles.\n");
        sb.append("- Never create, write, modify, or commit anything under a path starting with `.eneik/` "
                + "(e.g. `.eneik/records/...`, `.eneik/review-verdict.json`, `.eneik/task-plan.json`) unless "
                + "explicitly instructed by your task's verification/design gate instructions (e.g. required design check screenshots). That "
                + "directory belongs exclusively to the orchestration system's own internal bookkeeping, never "
                + "to feature work - any transient files there are stripped by the factory before merge.\n");
        sb.append("- Never edit the ROOT `.gitignore` (the top-level file, not `frontend/.gitignore` or any "
                + "other nested one). Operator directive 2026-07-24 (live incident): every branch that added "
                + "its own ignore rule to the root file independently caused a real merge conflict against "
                + "every OTHER parallel branch doing the same thing, even though none of them touched any "
                + "real product code - this was the single largest source of stuck PRs on a recent project. "
                + "The root .gitignore already covers the orchestrator's own paths; if your slice genuinely "
                + "needs to ignore build artifacts, add or extend a nested `.gitignore` scoped to your own "
                + "package/directory (e.g. `frontend/.gitignore`) instead - never the shared root file.\n");
        sb.append("- If the session reaches 8 back-and-forth messages, stop with a concrete blocker instead of looping.\n");
        sb.append("- If you read a status/lifecycle field (an enum with a terminal value like done, failed, "
                + "confirmed, or settled) to decide whether a transition is allowed, and later write a new value "
                + "in a separate statement, that write must be an atomically-guarded database update "
                + "(`UPDATE ... WHERE id = ? AND status = ?`, or your ORM's equivalent conditional/optimistic "
                + "update), never a plain read-then-save. A plain read-then-save leaves a window where a "
                + "concurrent request can change the same row in between, silently resurrecting or duplicating "
                + "work that already finished - a real incident class, not a style preference.\n");
        sb.append("- Any `Random`/`math.random`-style nondeterministic source, current-time value, or generated "
                + "ID that feeds a code path a test asserts against must be injectable/seedable, and the test "
                + "must supply a fixed seed so its outcome is reproducible. Any floating-point value that "
                + "crosses a JSON serialization boundary and is compared in a test must use an explicit, "
                + "type-safe comparison (parse to a known numeric type, or an approximate/tolerance comparison) "
                + "- never a raw ordering assertion against a JSON-path-extracted value. JSON has no canonical "
                + "numeric type in most languages' JSON libraries; comparing across two different inferred "
                + "types for the same value is a real, reproducible test failure, not a flake to ignore.\n\n");
        sb.append("Execution Notes:\n").append(executionNotesForRole(roleTag));
        return sb.toString();
    }

    private String roleAtomicGoal(WishlistEntity wishlist, String roleTag) {
        boolean recovery = isRecoveryWork(wishlist);
        if (recovery) {
            return switch (roleTag) {
                case "BARCAN-TAG-01" -> "Resolve the smallest architecture or service-boundary blocker from the follow-up wishlist item.";
                case "BARCAN-TAG-03" -> "Resolve the smallest design blocker from the closed Jules session and leave a precise handoff note.";
                case "BARCAN-TAG-02" -> "Resolve the smallest backend/API blocker from the closed Jules session and verify the affected path.";
                case "BARCAN-TAG-04" -> "Resolve the smallest AI/model/context blocker from the follow-up wishlist item and verify the affected path.";
                case "BARCAN-TAG-05" -> "Resolve the smallest build, Docker, CI, or deployment blocker from the follow-up wishlist item.";
                case "BARCAN-TAG-11" -> "Resolve the smallest frontend/browser blocker from the closed Jules session and verify the affected interaction.";
                case "BARCAN-TAG-06" -> "Resolve the smallest verification blocker from the closed Jules session and add or adjust the relevant test only.";
                case "BARCAN-TAG-07" -> "Resolve the smallest security, credential, or access-control blocker from the follow-up wishlist item.";
                case "BARCAN-TAG-08" -> "Resolve the smallest data, schema, migration, or parsing blocker from the follow-up wishlist item.";
                case "BARCAN-TAG-00" -> "Resolve the smallest integration or repository-hygiene blocker from the closed Jules session.";
                case "BARCAN-TAG-09" -> "Clarify the smallest delivery decision needed to unblock the follow-up wishlist item.";
                case "BARCAN-TAG-10" -> "Resolve the smallest compliance, legal wording, or policy blocker from the follow-up wishlist item.";
                case "BARCAN-TAG-12" -> "Resolve the smallest API contract ambiguity blocking backend or frontend from the follow-up wishlist item.";
                default -> "Resolve the smallest role-specific blocker from the closed Jules session without expanding scope.";
            };
        }
        return switch (roleTag) {
            case "BARCAN-TAG-01" -> "Define the smallest architecture or service-boundary decision needed for this JTBD slice.";
            case "BARCAN-TAG-03" -> "Define the smallest UI/design decision needed for this JTBD slice.";
            case "BARCAN-TAG-02" -> "Implement the smallest backend/API/data change needed for this JTBD slice.";
            case "BARCAN-TAG-04" -> "Implement the smallest AI/model/context change needed for this JTBD slice.";
            case "BARCAN-TAG-11" -> "Implement the smallest Svelte/browser interaction needed for this JTBD slice.";
            case "BARCAN-TAG-06" -> "Verify this JTBD slice with the smallest meaningful automated test set.";
            case "BARCAN-TAG-05" -> "Adjust only the build, Docker, or deployment setting needed for this JTBD slice.";
            case "BARCAN-TAG-07" -> "Implement the smallest security, credential, or access-control change needed for this JTBD slice.";
            case "BARCAN-TAG-08" -> "Implement the smallest data, schema, storage, migration, or parsing change needed for this JTBD slice.";
            case "BARCAN-TAG-00" -> "Integrate the completed slice, remove accidental artifacts, and verify the branch is merge-ready.";
            case "BARCAN-TAG-09" -> "Produce the smallest delivery decision, sequencing note, or spike result needed for this JTBD slice.";
            case "BARCAN-TAG-10" -> "Implement the smallest compliance, legal-disclaimer, policy, or regulatory-content change needed for this JTBD slice.";
            case "BARCAN-TAG-12" -> "Define the shared API contract (endpoints, request/response shape, DTOs) that backend and frontend will both build against for this JTBD slice.";
            default -> "Complete the smallest role-specific implementation step needed for this JTBD slice.";
        };
    }

    private String roleSpecificDod(String roleTag, boolean recovery) {
        if (recovery) {
            return "The role blocker is either fixed and verified, or replaced with one precise follow-up wishlist item. Role: " + roleTag;
        }
        return switch (roleTag) {
            case "BARCAN-TAG-01" -> "Architecture decision, service boundary, or ADR-style note exists and names the next implementation owner. Role: BARCAN-TAG-01";
            case "BARCAN-TAG-03" -> "Design artifact, UI state description, or screenshots exist. Reference docs/DESIGN_SYSTEM.md or state 'pending: design system not yet defined'. Role: BARCAN-TAG-03";
            case "BARCAN-TAG-02" -> "Backend/API/data behavior is implemented and covered by focused unit or integration tests. Role: BARCAN-TAG-02";
            case "BARCAN-TAG-04" -> "AI/model/context behavior is implemented or configured, with deterministic fallback behavior documented and verified. Role: BARCAN-TAG-04";
            case "BARCAN-TAG-11" -> "The browser UI implements the slice, integrates with the API where needed, and follows docs/DESIGN_SYSTEM.md. Role: BARCAN-TAG-11";
            case "BARCAN-TAG-06" -> "Automated tests verify the listed Acceptance Criteria and no generated test artifacts are committed. Role: BARCAN-TAG-06";
            case "BARCAN-TAG-05" -> "Build/deployment configuration is updated and the relevant local verification command passes. Role: BARCAN-TAG-05";
            case "BARCAN-TAG-07" -> "Security, credentials, permissions, or access-control behavior is verified without exposing secrets. Role: BARCAN-TAG-07";
            case "BARCAN-TAG-08" -> "Data model, migration, storage, parsing, or retention behavior is implemented and verified with focused tests. Role: BARCAN-TAG-08";
            // 2026-08-19: "integrated across touched components" is a claim about one slice. The defect this
            // role exists to catch lives BETWEEN slices, each of them correct: test-forty-ninth declares
            // PostgreSQL in docker-compose.yml, H2 in application.properties and no PostgreSQL driver in
            // pom.xml, written twelve minutes apart by two tasks that were each right about their own brief.
            // The condition that makes that checkable without the factory ever choosing a stack is a single
            // declared runtime contract from which every other artifact follows.
            case "BARCAN-TAG-00" -> "Every runtime artifact is derivable from the project's declared runtime contract "
                    + "(docs/architecture/adr-002-runtime-contract.md, owned by BARCAN-TAG-01): docker-compose.yml, "
                    + "the build manifest and the application configuration name the same services, the same "
                    + "connection targets and the same drivers. Where the contract does not yet name a service the "
                    + "product depends on, extend the contract first - never resolve a disagreement by changing one "
                    + "artifact to match another. Repository hygiene is clean and the merge path is verified. "
                    + "Role: BARCAN-TAG-00";
            case "BARCAN-TAG-09" -> "Delivery decision is recorded as a concise handoff note with one concrete next owner role and no implementation scope expansion. Role: BARCAN-TAG-09";
            case "BARCAN-TAG-10" -> "Compliance/legal/policy behavior or content is implemented with clear disclaimer boundaries and verification notes. Role: BARCAN-TAG-10";
            case "BARCAN-TAG-12" -> "A machine-readable API contract (OpenAPI/JSON Schema) exists, is grounded in the current data/domain model, and specifies endpoints, request/response shape, and error cases for both backend and frontend to build against. Role: BARCAN-TAG-12";
            default -> "The role-specific change is complete, verified, and documented in the PR summary. Role: " + roleTag;
        };
    }

    private String normalizeRoleTag(String value) {
        if (value != null && value.matches("BARCAN-TAG-\\d{2}")) {
            return value;
        }
        return "BARCAN-TAG-00";
    }

    private boolean isValidRoleTag(String value) {
        return value != null && value.matches("BARCAN-TAG-(0[0-9]|1[0-2])");
    }

    private String targetRoleForWishlist(WishlistEntity wishlist) {
        if (wishlist.getSourceRoleTag() != null && wishlist.getSourceRoleTag().contains(",")) {
            String firstTag = wishlist.getSourceRoleTag().split(",")[0].trim();
            if (isValidRoleTag(firstTag)) {
                return firstTag;
            }
        }
        if (isValidRoleTag(wishlist.getSourceRoleTag())) {
            return wishlist.getSourceRoleTag();
        }

        String explicitRole = firstNonTechLeadRole(wishlist.getDod());
        if (explicitRole != null) {
            return explicitRole;
        }

        return inferRoleFromWishlist(wishlist);
    }

    private String firstNonTechLeadRole(String value) {
        if (value == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("BARCAN-TAG-(0[0-9]|1[0-2])")
                .matcher(value);
        while (matcher.find()) {
            String role = matcher.group();
            if (!TECH_LEAD_ROLE_TAG.equals(role)) {
                return role;
            }
        }
        return null;
    }

    private boolean isRecoveryWork(WishlistEntity wishlist) {
        return wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.role_mismatch_followup
                || wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.self_falsification
                || wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.chaotic_debt;
    }

    private String inferRoleFromWishlist(WishlistEntity wishlist) {
        String source = ((wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getJtbd() != null ? wishlist.getJtbd() : "") + " "
                + (wishlist.getAcceptanceCriteria() != null ? wishlist.getAcceptanceCriteria() : "") + " "
                + (wishlist.getDod() != null ? wishlist.getDod() : "")).toLowerCase(java.util.Locale.ROOT);
        if (source.contains("merge") || source.contains("integration") || source.contains("repository hygiene")
                || source.contains("artifact") || source.contains("pr diff")) {
            return "BARCAN-TAG-00";
        }
        if (source.contains("architecture") || source.contains("mvc") || source.contains("microservice")
                || source.contains("service boundary") || source.contains("adr")) {
            return "BARCAN-TAG-01";
        }
        if (source.contains("security") || source.contains("auth") || source.contains("credential")
                || source.contains("permission") || source.contains("access-control") || source.contains("login")) {
            return "BARCAN-TAG-07";
        }
        if (source.contains("api contract") || source.contains("openapi") || source.contains("swagger")
                || source.contains("endpoint spec") || source.contains("contract-first")
                || source.contains("request/response schema")) {
            return "BARCAN-TAG-12";
        }
        if (source.contains("database") || source.contains("schema") || source.contains("migration")
                || source.contains("storage") || source.contains("csv") || source.contains("pdf")
                || source.contains("parse") || source.contains("upload")) {
            return "BARCAN-TAG-08";
        }
        if (source.contains("ai") || source.contains("llm") || source.contains("model")
                || source.contains("prompt") || source.contains("rag") || source.contains("embedding")) {
            return "BARCAN-TAG-04";
        }
        if (source.contains("legal") || source.contains("tax law") || source.contains("compliance")
                || source.contains("regulatory") || source.contains("disclaimer")) {
            return "BARCAN-TAG-10";
        }
        if (source.contains("test") || source.contains("qa") || source.contains("verify")
                || source.contains("verification") || source.contains("e2e")) {
            return "BARCAN-TAG-06";
        }
        if (source.contains("docker") || source.contains("deploy") || source.contains("ci")
                || source.contains("build") || source.contains("pipeline")) {
            return "BARCAN-TAG-05";
        }
        if (source.contains("design") || source.contains("mockup") || source.contains("wireframe")
                || source.contains("ux")) {
            return "BARCAN-TAG-03";
        }
        if (source.contains("frontend") || source.contains("svelte") || source.contains("browser")
                || source.contains("screen") || source.contains("page") || source.contains("button")
                || source.contains("form") || source.contains("ui")) {
            return "BARCAN-TAG-11";
        }
        return "BARCAN-TAG-02";
    }

    private String roleLabel(String roleTag) {
        return switch (roleTag) {
            case "BARCAN-TAG-00" -> "Integration Guardian";
            case "BARCAN-TAG-01" -> "Architecture";
            case "BARCAN-TAG-02" -> "Backend API";
            case "BARCAN-TAG-03" -> "Product Design";
            case "BARCAN-TAG-04" -> "AI/ML";
            case "BARCAN-TAG-05" -> "DevOps";
            case "BARCAN-TAG-06" -> "QA Verification";
            case "BARCAN-TAG-07" -> "Security";
            case "BARCAN-TAG-08" -> "Data";
            case "BARCAN-TAG-09" -> "Delivery Management";
            case "BARCAN-TAG-10" -> "Compliance";
            case "BARCAN-TAG-11" -> "Frontend UI";
            case "BARCAN-TAG-12" -> "API Contract";
            default -> "Role Worker";
        };
    }

    private String kanoClass(WishlistEntity wishlist, java.util.Set<String> extractedRoles) {
        if (extractedRoles.size() > 1) {
            return "Must-Be";
        }
        String source = ((wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getJtbd() != null ? wishlist.getJtbd() : "") + " "
                + (wishlist.getDod() != null ? wishlist.getDod() : "")).toLowerCase(java.util.Locale.ROOT);
        if (source.contains("kano: attractive") || source.contains("delight") || source.contains("wow")) {
            return "Attractive";
        }
        if (source.contains("kano: performance") || source.contains("faster") || source.contains("optimize")) {
            return "Performance";
        }
        if (wishlist.getLeanValue() == LeanValue.valuable) {
            return "Performance";
        }
        if (wishlist.getLeanValue() == LeanValue.waste) {
            return "Reverse/Waste";
        }
        if (wishlist.getLeanValue() == LeanValue.undetermined) {
            return "Undetermined";
        }
        return "Must-Be";
    }

    // 2026-08-03 (confirmed live incident, test-forty-first): this used to ALWAYS re-derive the domain by
    // keyword-scanning the wishlist's content/jtbd/dod text, discarding the compiler's own real, already-
    // decided per-slice classification (TaskSliceMetadata.cynefinDomain, now persisted on the wishlist row
    // - see ProjectFlowService's slice-creation loop). That re-derivation is fragile against a huge
    // embedded document: every task's content includes the ENTIRE replicated client brief (not just its
    // own slice), so ANY brief that happens to contain the English word "research" ANYWHERE - e.g. this
    // project's own added design-system note said "knowledge workers/researchers", describing the
    // product's target USERS, not a task property - false-triggers "complex" (spike, never merges) for
    // every task in the project regardless of role, mass-corrupting the readiness/coverage math (every
    // task got excluded from codeProducingItemCount as "auxiliary"). Real classification wins when present;
    // the keyword heuristic is now only a fallback for wishlist rows that never went through the
    // structured per-slice compile path (e.g. a raw top-level client wishlist).
    private String cynefinDomain(WishlistEntity wishlist) {
        if (wishlist.getCynefinDomain() != null && !wishlist.getCynefinDomain().isBlank()) {
            return wishlist.getCynefinDomain();
        }
        String source = ((wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getJtbd() != null ? wishlist.getJtbd() : "") + " "
                + (wishlist.getDod() != null ? wishlist.getDod() : "")).toLowerCase(java.util.Locale.ROOT);
        if (wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.self_falsification
                || source.contains("cynefin: chaotic")) {
            return "chaotic";
        }
        if (source.contains("cynefin: complex") || source.contains("spike") || source.contains("research") || source.contains("unknown")) {
            return "complex";
        }
        if (wishlist.getSource() == com.eneik.production.models.persistence.WishlistSource.role_mismatch_followup
                || source.contains("cynefin: complicated") || source.contains("integration") || source.contains("migration")) {
            return "complicated";
        }
        return "clear";
    }

    private String sliceTitle(WishlistEntity wishlist) {
        String content = wishlist.getContent();
        if (content != null && (content.startsWith("Internal slice ")
                || content.startsWith("Internal UI slice ")
                || content.startsWith("Internal work item ")
                || content.startsWith("Internal UI work item "))) {
            return compactLines(englishMetadata(content, "Compiled JTBD slice " + shortId(wishlist.getId())), 140);
        }
        return "Compiled JTBD slice " + shortId(wishlist.getId());
    }

    // Phase follow-up (2026-07-23, operator directive): "на фронтенде все должно быть предельно
    // информативно... не должно быть одинаковых названий" - task.title itself is a fixed per-role
    // template ("API Slice", "UI Slice"), identical across every task sharing a role, and
    // payload.role_atomic_goal is equally generic (one fixed sentence per role, confirmed live: byte-
    // identical across every "UI Slice" task in a project). The one genuinely distinguishing per-task
    // string that already exists is buried inside the wishlist content wrapper
    // (ProjectFlowService.internalSliceContent: "Internal work item N (ROLE) from wishlist <uuid>:
    // <the real slice title>\n\n<parent brief>") - extracts just that title segment (e.g. "Bookmarks
    // Management UI", "Authentication Backend API") so the frontend can show it as the primary label
    // instead of the repeated role template. Backend naming (task.title, Jules session titles) is
    // unaffected - this is purely an additional display-only payload field.
    private String sliceDisplayTitle(WishlistEntity wishlist) {
        String content = wishlist.getContent();
        if (content == null || !(content.startsWith("Internal slice ") || content.startsWith("Internal UI slice ")
                || content.startsWith("Internal work item ") || content.startsWith("Internal UI work item "))) {
            return null;
        }
        int colonIdx = content.indexOf(": ");
        if (colonIdx < 0) {
            return null;
        }
        String afterColon = content.substring(colonIdx + 2);
        int newlineIdx = afterColon.indexOf('\n');
        String title = (newlineIdx >= 0 ? afterColon.substring(0, newlineIdx) : afterColon).trim();
        return title.isBlank() ? null : title;
    }

    private String fileScopeSource(WishlistEntity wishlist) {
        return ((wishlist.getContent() != null ? wishlist.getContent() : "") + " "
                + (wishlist.getJtbd() != null ? wishlist.getJtbd() : "") + " "
                + (wishlist.getAcceptanceCriteria() != null ? wishlist.getAcceptanceCriteria() : "")).trim();
    }

    private String englishMetadata(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String compact = compactLines(value, 2_000);
        String lower = compact.toLowerCase(java.util.Locale.ROOT);
        // Pass 2 (Barcan Marcus Actualist Grounding): never reject Russian/Cyrillic operator intent.
        // Only replace known empty legacy placeholders.
        if ("automate and transform".equals(lower)
                || "given task merged, then verify feature".equals(lower)) {
            return fallback;
        }
        return compact;
    }

    private String fallbackJtbd(WishlistEntity wishlist) {
        return "When this slice is delivered, the user can complete one small verifiable capability safely, so project progress is measurable without a long Jules session.";
    }

    // ACP-104 - a default is a decision. This went through englishMetadata, which substitutes the fallback
    // whenever containsNonEnglishSignal fires, so on a project whose client writes in Russian every criterion
    // the client stated was replaced before the task ever reached the agent. What arrived instead were three
    // statements about process - the diff is small, the scope is clean, a blocker is recorded - and not one of
    // them can be false of a product that does nothing the client asked for. A criterion that cannot be false
    // is not a criterion. The stated one is now kept verbatim and the process statements are appended rather
    // than swapped in, so the task carries a falsifier about the product as well as about the work.
    private String acceptanceCriteriaFor(WishlistEntity wishlist) {
        String stated = wishlist.getAcceptanceCriteria();
        if (stated == null || stated.isBlank()) {
            return fallbackAcceptanceCriteria(wishlist);
        }
        return compactLines(stated, 3_500) + "\n" + fallbackAcceptanceCriteria(wishlist);
    }

    /**
     * The three process statements appended to every task's criterion, and - until 2026-08-23 - substituted
     * for it whenever the client wrote in a language englishMetadata rejected. Public because
     * DeliveredWorkJudgmentService has to be able to recognise a criterion that consists of nothing else:
     * every task compiled before that date carries this text alone, and a task judged SATISFIED against it
     * has been judged against statements that cannot be false of a product that does nothing at all.
     */
    public static final String PROCESS_ACCEPTANCE_CRITERIA =
            "Given this role completes the Atomic Goal, When the relevant verification command runs, Then the change passes without unrelated scope.\n"
                    + "Given the change is reviewed, When the PR diff is inspected, Then it contains only source, config, test, or documentation files needed for this slice.\n"
                    + "Given a blocker remains after one objective attempt, When the Jules session would otherwise loop, Then the agent stops and records one concrete blocker or follow-up.";

    private String fallbackAcceptanceCriteria(WishlistEntity wishlist) {
        return PROCESS_ACCEPTANCE_CRITERIA;
    }

    // 2026-08-07 (Gricean quantity-optimal grounding, ACP-101). `wishlist` here is always a compiler-
    // generated slice, never the root client wishlist itself (see ProjectFlowService.internalSliceContent,
    // which no longer duplicates the root brief into the slice's own content column). Retrieves only the
    // excerpt(s) of the ROOT brief relevant to this slice's own role/JTBD/acceptance-criteria - the most
    // precise query available at this point in the pipeline, since those fields are already fully formed.
    // Applies uniformly regardless of how long the root brief is: a short brief is not exempt from the same
    // relevance filter, since even a short client message can mix concerns that don't all belong in the
    // same task (operator directive: "длина брифа не важна, если там избыточная для задачи информация").
    // Package-private (not private) so TechnicalLeadCompilerTest can exercise this directly - the novel,
    // risk-bearing logic of this whole change, worth testing in isolation from the much larger
    // createTaskFromWishlist call graph.
    String buildGroundedOriginalBrief(WishlistEntity wishlist, String roleTag, String jtbd, String acceptanceCriteria) {
        UUID rootWishlistId = wishlist.getOriginWishlistId();
        if (rootWishlistId == null) {
            // This wishlist IS the root (never sliced, or a non-compiler-generated source) - nothing to
            // retrieve from, its own content is the only text there is.
            return wishlist.getContent();
        }
        String retrievalQuery = roleLabel(roleTag) + ". " + defaultText(jtbd, "") + " " + defaultText(acceptanceCriteria, "");
        java.util.List<com.eneik.production.services.GeminiContextService.RetrievedChunk> relevant;
        try {
            relevant = geminiContextService.retrieveRelevantContext(
                    retrievalQuery, ORIGINAL_BRIEF_RETRIEVAL_TOP_K, "client_brief:" + rootWishlistId);
        } catch (Exception e) {
            log.warn("TechnicalLeadCompiler: brief retrieval failed for slice wishlist {} (root {}), " +
                    "falling back to the raw root brief: {}", wishlist.getId(), rootWishlistId, e.getMessage());
            relevant = java.util.List.of();
        }
        if (!relevant.isEmpty()) {
            return relevant.stream()
                    .map(com.eneik.production.services.GeminiContextService.RetrievedChunk::content)
                    .collect(java.util.stream.Collectors.joining("\n\n---\n\n"));
        }
        // RAG unavailable (feature flag off, embedding call failed, or nothing indexed yet for this root) -
        // degrade to a capped raw read of the root brief rather than leaving the task ungrounded entirely.
        String rawRoot = wishlistRepository.findById(rootWishlistId).map(WishlistEntity::getContent).orElse(null);
        return rawRoot == null || rawRoot.isBlank() ? wishlist.getContent() : rawRoot;
    }

    private String defaultText(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private String compactLines(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        String compact = value.replaceAll("[ \\t\\x0B\\f\\r]+", " ").trim();
        compact = compact.replaceAll("\\n{3,}", "\n\n");
        if (compact.length() <= maxLength) {
            return compact;
        }
        return compact.substring(0, Math.max(0, maxLength - 3)) + "...";
    }

    private String shortId(UUID id) {
        if (id == null) {
            return "unknown";
        }
        return id.toString().substring(0, 8);
    }

    private String getRoleSpecificAssignment(WishlistEntity wishlist, String roleTag) {
        String content = wishlist.getContent();
        String jtbd = wishlist.getJtbd();
        String taskSubject = (jtbd != null && !jtbd.isBlank() && !jtbd.toLowerCase(java.util.Locale.ROOT).contains("automate and transform")) ? jtbd : content;
        taskSubject = englishTaskSubject(wishlist, taskSubject);

        // Truncate to a single concise sentence or 120 chars if taskSubject is still too long/raw
        if (taskSubject != null && taskSubject.length() > 120) {
            int dotIndex = taskSubject.indexOf('.');
            if (dotIndex > 20 && dotIndex < 120) {
                taskSubject = taskSubject.substring(0, dotIndex + 1);
            } else {
                taskSubject = taskSubject.substring(0, 117) + "...";
            }
        }

        switch (roleTag) {
            case "BARCAN-TAG-03":
                return "Design the user interface, screen states, and visual interaction elements for: \"" + taskSubject + "\" using docs/DESIGN_SYSTEM.md.";
            case "BARCAN-TAG-02":
                return "Implement backend business logic, API endpoints, database migrations, and unit tests for: \"" + taskSubject + "\".";
            case "BARCAN-TAG-11":
                return "Implement frontend components, browser interactions, and API integration for: \"" + taskSubject + "\" using docs/DESIGN_SYSTEM.md.";
            case "BARCAN-TAG-06":
                return "Write automated E2E and integration tests to verify: \"" + taskSubject + "\".";
            case "BARCAN-TAG-05":
                return "Configure the CI/CD pipeline, Dockerfile, build settings, and deployment environment for: \"" + taskSubject + "\".";
            default:
                return "Implement the technical requirements for role " + roleTag + " for: \"" + taskSubject + "\".";
        }
    }

    private String englishTaskSubject(WishlistEntity wishlist, String rawSubject) {
        if (rawSubject == null || rawSubject.isBlank()) {
            return "the requested product capability from wishlist item " + wishlist.getId();
        }
        // Pass 2 (Barcan Marcus Actualist Grounding): preserve Russian/Cyrillic and any other language verbatim.
        return rawSubject.replaceAll("\\s+", " ").trim();
    }
}
