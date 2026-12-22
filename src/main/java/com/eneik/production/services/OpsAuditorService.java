package com.eneik.production.services;

import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.models.persistence.TargetContext;
import com.eneik.production.models.persistence.TaskEntity;
import com.eneik.production.models.persistence.TaskStatus;
import com.eneik.production.models.persistence.LeanValue;
import com.eneik.production.models.persistence.WishlistEntity;
import com.eneik.production.models.persistence.WishlistSource;
import com.eneik.production.models.persistence.WishlistStatus;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.logging.LogScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Embedded ops auditor (2026-07-25, operator directive: "too few systemic decisions... embed an
 * auditor like you right inside the backend... one that will push automation through and fix small bugs").
 * This is an automated version of exactly what the human orchestrator (this session) spent the last several
 * hours doing by hand: query real system state, diagnose what's actually blocking progress, apply a narrow,
 * safe, evidence-based fix.
 *
 * Design principle, explicitly requested wide-but-bounded: Gemini decides WHICH real, gathered evidence is
 * worth acting on and WHEN (no hardcoded "if X then always Y" rule forcing every case through one path) -
 * but it can only ever call a small, curated, pre-vetted TOOL SET (dismissOrphanedWishlist,
 * createTargetedRecoveryTask, flagForHumanReview), each of which re-validates its own precondition in code
 * before doing anything (defense in depth - the LLM's tool choice is trusted, but never its claim that a
 * precondition holds). It never gets raw SQL, git, or code-editing access. This mirrors the testimony-vs-
 * evidence principle already built into this codebase: the auditor only ever acts on independently-verified
 * facts gathered by this class itself, never on the LLM's own unverified assertions.
 *
 * createTargetedRecoveryTask (2026-08-07) closes the gap the class javadoc originally left open under the
 * name markTaskFailedWithEvidence: when a task is permanently retired as `failed` with no replacement
 * (iteration-admission poka-yoke, circuit-breaker exhaustion - see JulesDispatchService/ProjectFlowService),
 * any dependent task stuck waiting on it stays stuck forever unless something creates a real replacement
 * carrying the exact same role/featureId/semantic-key ClientDeliverableReadinessService.isDependencySatisfied
 * looks for. This is that something - a real task, not a hopeful wishlist that may or may not decompose into
 * a matching one.
 *
 * Deliberately excludes judgment calls about code CORRECTNESS (e.g. "this PR should be closed because it
 * would revert an architectural fix" - the real PR#78 decision made by the operator tonight) from the
 * autonomous tool set - that requires understanding product/architectural intent, not just reconciling
 * mechanical state drift. Only mechanical, structurally-verifiable reconciliation is in scope for v1.
 */
@Service
public class OpsAuditorService {
    private static final Logger log = LoggerFactory.getLogger(OpsAuditorService.class);
    static final int MAX_EVIDENCE_PER_BATCH = 5;
    public static final String RECOVERY_ATTEMPTS_KEY = "recovery_attempts";
    public static final String ATTEMPT_NUMBER_KEY = "attempt_number";
    public static final String ESCALATION_STATE_KEY = "escalation_state";
    public static final String BLOCKED_ESCALATION_VALUE = "blocked_escalation";
    public static final int MAX_ATTEMPTS_PER_TASK = 2;
    static final String RECOVERY_TITLE_PREFIX = "Recovery: ";
    static final int MAX_TASK_TITLE_LENGTH = 80;
    private static final Pattern LEADING_RECOVERY_PREFIX = Pattern.compile("(?i)^(?:recovery:\\s*)+");
    private static final Pattern INHERITED_FLYWAY_BLOCK = Pattern.compile(
            "(?ms)^[ \\t]*MANDATORY Flyway version\\b.*?(?:\\r?\\n\\s*\\r?\\n|\\z)");

    private final ProjectRepository projectRepository;
    private final WishlistRepository wishlistRepository;
    private final TaskRepository taskRepository;
    private final SystemSettingsServiceAccessor settingsService;
    private final MLPredictionServiceClient mlPredictionServiceClient;
    private final GeminiContextService geminiContextService;
    private final ClientDeliverableReadinessService readinessService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // Self-injected proxy reference (2026-08-07, same pattern/reason as ProcessControlService.self and
    // ProjectFlowService.self): createTargetedRecoveryTask is called from executeDecision within this same
    // class - a plain `this.` self-invocation bypasses the Spring AOP proxy entirely, so @Transactional on
    // it would silently never activate, leaving the check-then-create race (two near-concurrent audit
    // cycles on the same project both deciding to recover the same failed task) genuinely unguarded.
    // @Lazy breaks the constructor circular dependency this would otherwise create.
    private final OpsAuditorService self;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.quality.MainHealthCircuitBreaker mainHealthCircuitBreaker;

    public void setMainHealthCircuitBreaker(com.eneik.production.services.quality.MainHealthCircuitBreaker mainHealthCircuitBreaker) {
        this.mainHealthCircuitBreaker = mainHealthCircuitBreaker;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService;

    public void setGitHubPullRequestService(com.eneik.production.services.github.GitHubPullRequestService gitHubPullRequestService) {
        this.gitHubPullRequestService = gitHubPullRequestService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.eneik.production.repositories.JulesSessionRepository julesSessionRepository;

    public void setJulesSessionRepository(com.eneik.production.repositories.JulesSessionRepository julesSessionRepository) {
        this.julesSessionRepository = julesSessionRepository;
    }

    public OpsAuditorService(ProjectRepository projectRepository,
                              WishlistRepository wishlistRepository,
                              TaskRepository taskRepository,
                              com.eneik.production.services.settings.SystemSettingsService settingsService,
                              MLPredictionServiceClient mlPredictionServiceClient,
                              GeminiContextService geminiContextService,
                              ClientDeliverableReadinessService readinessService,
                              @org.springframework.context.annotation.Lazy OpsAuditorService self) {
        this.projectRepository = projectRepository;
        this.wishlistRepository = wishlistRepository;
        this.taskRepository = taskRepository;
        this.settingsService = settingsService::effectiveBoolean;
        this.mlPredictionServiceClient = mlPredictionServiceClient;
        this.geminiContextService = geminiContextService;
        this.readinessService = readinessService;
        this.self = self;
    }

    // Thin functional seam so the constructor above doesn't need to import the concrete settings class
    // twice under two different names - purely a readability choice, not a real abstraction boundary.
    @FunctionalInterface
    private interface SystemSettingsServiceAccessor {
        boolean effectiveBoolean(String key);
    }

    @Scheduled(cron = "${ops-auditor.cron:0 */30 * * * ?}")
    public void runAuditCycle() {
        if (!settingsService.effectiveBoolean("ops_auditor_enabled")) {
            return;
        }
        List<ProjectEntity> activeProjects = null;
        try {
            activeProjects = projectRepository.findByStatusOrderByCreatedAtDesc(ProjectStatus.active);
        } catch (Exception ignored) {
        }
        if (activeProjects == null || activeProjects.isEmpty()) {
            activeProjects = projectRepository.findAll().stream()
                    .filter(p -> p.getStatus() == ProjectStatus.active)
                    .toList();
        }
        for (ProjectEntity project : activeProjects) {
            // Operator directive (2026-07-25): correct PROJECT:{id} scope per project, not SYSTEM for the
            // whole loop - same fix applied to GeminiProjectObserverService for the same reason.
            LogScope.project(project.getId());
            try {
                auditProject(project);
            } catch (Exception e) {
                log.error("OpsAuditorService: audit cycle failed for project {}: {}", project.getId(), e.getMessage(), e);
            } finally {
                LogScope.clear();
            }
        }
    }

    /** One piece of gathered, independently-verified evidence - never the LLM's own claim. */
    private record Evidence(String kind, String subjectId, String description) {
    }

    private void auditProject(ProjectEntity project) {
        List<Evidence> evidence = self.gatherAllEvidence(project);
        if (evidence.isEmpty()) {
            // Barcan condition (SYSTEMIC_REPAIR_PLAN_2026-08-17, defect D5): returning silently makes three
            // operationally different FACTORY states indistinguishable from outside - "swept, found nothing",
            // "did not sweep", and "service stopped". Declaring the outcome turns the first into an ABSTAIN
            // carrying its own witness (which gatherers were consulted) instead of an absence. This is a
            // factory-scope fact about the auditor itself; it says nothing about value delivery or about the
            // client's product, and must never be read as either.
            // Confirmed live 2026-08-17: two consecutive sweeps emitted no line at all while three terminally
            // failed tasks sat in the project, and the service's liveness could not be established from
            // outside at all - only by reading this method's source.
            // NOT the F56 defect (an action denied 35x in 35min with an empty work set): this is a periodic
            // sweep, once per 30 minutes per project, and its information content is non-zero precisely
            // because liveness is otherwise unobservable. A sweep must never be rate-limited into silence -
            // that is how monitoring stops without anyone noticing.
            log.info("OpsAuditorService: project {} - swept, 0 evidence item(s) from gatherers "
                            + "[orphaned_wishlist_behind_failed_task, orphaned_dependency_chain]; "
                            + "ABSTAIN - no decision requested",
                    project.getName());
            return;
        }

        int totalExecuted = 0;
        int totalBatches = (evidence.size() + MAX_EVIDENCE_PER_BATCH - 1) / MAX_EVIDENCE_PER_BATCH;
        for (int offset = 0; offset < evidence.size(); offset += MAX_EVIDENCE_PER_BATCH) {
            List<Evidence> batch = evidence.subList(offset, Math.min(offset + MAX_EVIDENCE_PER_BATCH, evidence.size()));
            int batchIndex = (offset / MAX_EVIDENCE_PER_BATCH) + 1;
            String prompt = buildAuditPrompt(project, batch);
            String memorillaContext = "";
            try {
                String block = geminiContextService.buildLatentSemanticMemoryBlock(prompt);
                memorillaContext = block != null ? block : "";
            } catch (Exception e) {
                log.warn("OpsAuditorService: Memorilla K=16 retrieval failed for project {} (batch {}/{}): {}",
                        project.getName(), batchIndex, totalBatches, e.getMessage());
            }
            String systemInstruction = "You are a cautious, evidence-only operations auditor. You may ONLY act on the evidence "
                    + "given to you in this prompt - never invent additional facts. Respond with strict JSON only.\n\n"
                    + memorillaContext;
            String response = mlPredictionServiceClient.chatCritical(prompt, systemInstruction);
            List<AuditorDecision> decisions = parseDecisions(response);
            for (AuditorDecision decision : decisions) {
                executeDecision(project, decision);
                totalExecuted++;
            }
        }
        if (totalExecuted == 0) {
            log.info("OpsAuditorService: project {} - {} evidence item(s) gathered across {} batch(es), Gemini returned no actionable decisions",
                    project.getName(), evidence.size(), totalBatches);
        }
    }

    // 2026-08-07 (confirmed live incident, test-forty-third - same bug class as
    // ClientDeliverableReadinessService.computeForProject, found the same night): the evidence-gathering
    // walk below (via gatherOrphanedDependencyChainEvidence -> findDeadDependencyRoot) touches
    // TaskEntity.dependsOn, a lazy self-reference - without a transaction spanning the whole gather, a
    // proxy not already resident in whatever short session loaded the initial task list throws
    // LazyInitializationException ("no Session"). Scoped to ONLY the read-only evidence gather, not the
    // whole auditProject cycle - the Gemini call and executeDecision's real writes happen OUTSIDE this
    // transaction, same "short admit/decide transaction, slow work after" split already applied 4 times
    // tonight elsewhere (ProjectFlowService.dispatchFalsificationAudit and friends) - wrapping the network
    // call in a transaction too would just reintroduce that exact bug class in a new place. Routed through
    // self (see this class's own self field javadoc) since a plain `this.` call would bypass the proxy and
    // silently never open the transaction at all.
    @Transactional(readOnly = true)
    public List<Evidence> gatherAllEvidence(ProjectEntity project) {
        List<Evidence> evidence = new ArrayList<>(gatherOrphanedWishlistEvidence(project));
        evidence.addAll(gatherOrphanedDependencyChainEvidence(project));
        return evidence;
    }

    private List<Evidence> gatherOrphanedWishlistEvidence(ProjectEntity project) {
        List<Evidence> evidence = new ArrayList<>();
        List<WishlistEntity> candidateWishlists = wishlistRepository.findByProjectId(project.getId()).stream()
                .filter(w -> w.getCompiledByRole() != null)
                .filter(w -> w.getStatus() != WishlistStatus.dismissed)
                .toList();
        for (WishlistEntity wishlist : candidateWishlists) {
            List<TaskEntity> derivedTasks = taskRepository.findBySourceWishlistIdIn(List.of(wishlist.getId()));
            if (derivedTasks.isEmpty()) {
                continue;
            }
            boolean anySucceeded = derivedTasks.stream()
                    .anyMatch(t -> t.getStatus() == TaskStatus.done || t.getStatus() == TaskStatus.spike_completed);
            if (anySucceeded) {
                continue;
            }
            boolean allTerminalFailed = derivedTasks.stream().allMatch(t -> t.getStatus() == TaskStatus.failed);
            if (!allTerminalFailed) {
                continue;
            }
            String reasons = derivedTasks.stream()
                    .map(t -> t.getId() + ": " + (t.getJulesDispatchStatus() == null ? "(no reason recorded)" : t.getJulesDispatchStatus()))
                    .reduce("", (a, b) -> a.isEmpty() ? b : a + " | " + b);
            evidence.add(new Evidence("orphaned_wishlist_behind_failed_task", wishlist.getId().toString(),
                    "Wishlist " + wishlist.getId() + " (status=" + wishlist.getStatus() + ") has " + derivedTasks.size()
                            + " derived task(s), ALL terminally failed, none ever succeeded. This wishlist will "
                            + "permanently block the 100%-merged compiler-admission gate unless dismissed. Task failure reason(s): "
                            + reasons));
        }
        return evidence;
    }

    /**
     * 2026-08-08 (engineering invariant #14, generalized after a live incident showed the original trigger
     * was itself too narrow - test-forty-third: of 5 orphaned failures, only 2 ever got recovered, because
     * this method only ever looked for a task CURRENTLY stuck (`queued`/`blocked`) behind a dead dependency.
     * The other 3 were invisible to it forever, not just slow to be found: 2 had zero dependents anywhere
     * (leaf-level scope nobody's own dependsOn ever pointed at), 1 had a dependent that proceeded anyway
     * (an early-unblock or similar path let it go ahead without waiting) - "is anything visibly stuck right
     * now" was never the real question; "does this failed task have a live replacement" always was, and
     * {@link ClientDeliverableReadinessService#isDependencySatisfied} already answers exactly that,
     * correctly, and is the SAME check {@link #createTargetedRecoveryTask} re-verifies at execution time -
     * reusing it directly here means evidence-gathering can never again silently diverge from what actually
     * gets verified, and it finds every genuinely orphaned failure in the project up front, not only the
     * ones lucky enough to currently have something visibly stuck behind them. Auxiliary (DECISION-stage/
     * `complex`-Cynefin) failures are skipped - they were never counted toward feature-completion readiness
     * in the first place, so recovering one buys nothing.
     */
    private List<Evidence> gatherOrphanedDependencyChainEvidence(ProjectEntity project) {
        List<Evidence> evidence = new ArrayList<>();
        List<TaskEntity> projectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        for (TaskEntity task : projectTasks) {
            if (task.getStatus() != TaskStatus.failed || task.getRole() == null || task.getFeatureId() == null) {
                continue;
            }
            if (isEscalatedTask(task)) {
                continue;
            }
            if (readinessService.isAuxiliaryTask(task)) {
                continue;
            }
            if (readinessService.isDependencySatisfied(task)) {
                continue;
            }
            if (hasOpenRecoveryTaskFor(projectTasks, task)) {
                continue;
            }
            evidence.add(new Evidence("orphaned_dependency_chain", task.getId().toString(),
                    "Task " + task.getId() + " (role=" + task.getRole().getTag() + ", title=\"" + task.getTitle()
                            + "\") is terminally failed with no live replacement anywhere in the project - "
                            + "regardless of whether anything is currently visibly stuck behind it, this is "
                            + "undelivered scope its epic needs before it can ever reach 100% complete. "
                            + "Original failure reason: " + (task.getJulesDispatchStatus() == null
                                    ? "(none recorded)" : task.getJulesDispatchStatus())));
        }
        return evidence;
    }

    private boolean hasOpenRecoveryTaskFor(List<TaskEntity> projectTasks, TaskEntity failedTask) {
        if (failedTask == null || failedTask.getId() == null) {
            return false;
        }
        String failedIdStr = failedTask.getId().toString();
        UUID failedFeatureId = failedTask.getFeatureId();
        String failedRoleTag = failedTask.getRole() != null ? failedTask.getRole().getTag() : null;
        String failedGoal = normalizeGoalTitle(failedTask.getTitle());

        return projectTasks.stream().anyMatch(t -> {
            if (t == null || t.getStatus() == TaskStatus.failed) {
                return false;
            }
            if (failedTask.getId().equals(t.getId())) {
                return false;
            }
            if (t.getPayload() != null
                    && failedIdStr.equals(t.getPayload().path(RECOVERS_FAILED_TASK_ID_KEY).asText(""))) {
                return true;
            }
            String candidateRoleTag = t.getRole() != null ? t.getRole().getTag() : null;
            if (failedRoleTag == null || !failedRoleTag.equals(candidateRoleTag)) {
                return false;
            }
            if (failedFeatureId != null) {
                return failedFeatureId.equals(t.getFeatureId());
            }
            return t.getFeatureId() == null && !failedGoal.isEmpty() && failedGoal.equals(normalizeGoalTitle(t.getTitle()));
        });
    }

    private static String normalizeGoalTitle(String title) {
        if (title == null) {
            return "";
        }
        return LEADING_RECOVERY_PREFIX.matcher(title.trim()).replaceFirst("").trim().toLowerCase(java.util.Locale.ROOT);
    }

    private String buildAuditPrompt(ProjectEntity project, List<Evidence> evidence) {
        StringBuilder evidenceBlock = new StringBuilder();
        for (Evidence e : evidence) {
            evidenceBlock.append("- [").append(e.kind()).append("] subjectId=").append(e.subjectId())
                    .append(": ").append(e.description()).append("\n");
        }
        return """
                Project: %s

                GATHERED EVIDENCE (independently verified by the orchestrator's own code, not your own claim):
                %s

                Available tools (call ONLY these, with these exact argument shapes):
                1. "dismissOrphanedWishlist" {"wishlistId": "<uuid>", "reasoning": "..."} - marks a wishlist
                   dismissed. Only valid for evidence of kind orphaned_wishlist_behind_failed_task. The
                   orchestrator will re-verify the precondition (all derived tasks terminally failed, none
                   succeeded) before actually applying this - if it no longer holds, the call is a safe no-op.
                2. "createTargetedRecoveryTask" {"subjectId": "<uuid>", "reasoning": "..."} - only valid for
                   evidence of kind orphaned_dependency_chain. subjectId is the terminally failed task with no
                   replacement. Creates a real new task carrying the exact same role/feature/semantic identity
                   as the failed one, so the dependent task(s) waiting on it can recognize it as a genuine
                   replacement once it merges. The orchestrator re-verifies the failed task is still failed
                   and still has no replacement before actually creating anything - a safe no-op otherwise.
                   Use this whenever the failure looks like it can genuinely be retried (a transient blocker,
                   an environment issue, an implementation that needs another attempt) - not when the original
                   requirement itself may no longer be valid.
                3. "flagForHumanReview" {"subjectId": "<uuid>", "reasoning": "..."} - use this instead of #1/#2
                   whenever you are not fully confident the mechanical action is correct, or the evidence
                   suggests a real product/architectural judgment call (e.g. a task failed because the
                   underlying requirement might no longer be valid, not because it was truly superseded,
                   duplicate work, or a retryable failure).

                For EACH evidence item, decide independently: call exactly one tool. Do not invent a fourth
                tool. Do not act on anything not listed in the evidence above.
                Keep each "reasoning" concise (<= 120 characters, no restating of the input evidence).

                Respond with STRICT JSON only, no prose, no markdown fences:
                {"decisions": [
                  {"tool": "dismissOrphanedWishlist", "args": {"wishlistId": "...", "reasoning": "..."}},
                  {"tool": "createTargetedRecoveryTask", "args": {"subjectId": "...", "reasoning": "..."}},
                  {"tool": "flagForHumanReview", "args": {"subjectId": "...", "reasoning": "..."}}
                ]}
                """.formatted(project.getName(), evidenceBlock);
    }

    record AuditorDecision(String tool, String subjectId, String reasoning) {
    }

    List<AuditorDecision> parseDecisions(String response) {
        if (response == null || response.isBlank()) {
            return List.of();
        }
        String cleaned = response.trim();
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end < 0 || end <= start) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(cleaned.substring(start, end + 1));
            JsonNode rawDecisions = root.path("decisions");
            if (!rawDecisions.isArray()) {
                return List.of();
            }
            List<AuditorDecision> result = new ArrayList<>();
            for (JsonNode d : rawDecisions) {
                AuditorDecision decision = extractDecision(d);
                if (decision != null) {
                    result.add(decision);
                }
            }
            return result;
        } catch (Exception e) {
            List<AuditorDecision> salvaged = salvageCompleteDecisions(cleaned.substring(start));
            if (!salvaged.isEmpty()) {
                log.warn("OpsAuditorService: parsed {} complete decision(s) from truncated response (discarded truncated tail; original parse error: {})",
                        salvaged.size(), e.getMessage());
                return salvaged;
            }
            log.warn("OpsAuditorService: failed to parse Gemini response as structured decisions, treating as no action: {}", e.getMessage());
            return List.of();
        }
    }

    private AuditorDecision extractDecision(JsonNode d) {
        if (d == null || !d.isObject()) {
            return null;
        }
        String tool = d.path("tool").asText("");
        if (tool.isBlank()) {
            return null;
        }
        JsonNode args = d.path("args");
        if (!args.isObject()) {
            return null;
        }
        String subjectId = args.path("wishlistId").asText("");
        if (subjectId.isBlank()) {
            subjectId = args.path("subjectId").asText("");
        }
        if (subjectId.isBlank()) {
            return null;
        }
        String reasoning = args.path("reasoning").asText("(no reasoning given)");
        return new AuditorDecision(tool, subjectId, reasoning);
    }

    private List<AuditorDecision> salvageCompleteDecisions(String json) {
        int arrayStart = findDecisionsArrayStart(json);
        if (arrayStart < 0) {
            return List.of();
        }
        List<AuditorDecision> salvaged = new ArrayList<>();
        int len = json.length();
        int i = arrayStart;
        while (i < len) {
            i = skipWhitespace(json, i);
            if (i < len && json.charAt(i) == ',') {
                i++;
                continue;
            }
            if (i >= len || json.charAt(i) == ']') {
                break;
            }
            if (json.charAt(i) != '{') {
                break;
            }
            int objEnd = findBalancedObjectEnd(json, i);
            if (objEnd < 0) {
                break;
            }
            String candidate = json.substring(i, objEnd + 1);
            try {
                JsonNode node = objectMapper.readTree(candidate);
                AuditorDecision decision = extractDecision(node);
                if (decision != null) {
                    salvaged.add(decision);
                }
            } catch (Exception ignored) {
                // Malformed decision object - discard strictly.
            }
            i = objEnd + 1;
        }
        return salvaged;
    }

    private int findDecisionsArrayStart(String json) {
        boolean inString = false;
        boolean escaped = false;
        int braceDepth = 0;
        int bracketDepth = 0;
        int len = json.length();
        for (int i = 0; i < len; i++) {
            char c = json.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                if (braceDepth == 1 && bracketDepth == 0) {
                    int keyEnd = findStringEnd(json, i);
                    if (keyEnd < 0) {
                        return -1;
                    }
                    String key = json.substring(i + 1, keyEnd);
                    i = keyEnd;
                    if ("decisions".equals(key)) {
                        int cursor = skipWhitespace(json, i + 1);
                        if (cursor < len && json.charAt(cursor) == ':') {
                            cursor = skipWhitespace(json, cursor + 1);
                            if (cursor < len && json.charAt(cursor) == '[') {
                                return cursor + 1;
                            }
                        }
                        return -1;
                    }
                } else {
                    inString = true;
                }
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']') {
                bracketDepth--;
            }
        }
        return -1;
    }

    private int findBalancedObjectEnd(String s, int openBraceIndex) {
        boolean inString = false;
        boolean escaped = false;
        int depth = 0;
        for (int i = openBraceIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private int findStringEnd(String s, int openQuoteIndex) {
        boolean escaped = false;
        for (int i = openQuoteIndex + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    private int skipWhitespace(String s, int index) {
        int i = index;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private void executeDecision(ProjectEntity project, AuditorDecision decision) {
        switch (decision.tool()) {
            case "dismissOrphanedWishlist" -> dismissOrphanedWishlist(project, decision);
            case "createTargetedRecoveryTask" -> {
                if (self.createTargetedRecoveryTask(project, decision)) {
                    closeSupersededPullRequestsForFailedTask(project, decision.subjectId());
                }
            }
            case "flagForHumanReview" -> fileUnresolvedSubjectAsScope(project, decision);
            default -> log.warn("OpsAuditorService: Gemini requested unknown tool '{}' (subject {}) - ignored, not in the whitelist",
                    decision.tool(), decision.subjectId());
        }
    }

    /**
     * 2026-08-23 (F3). This tool used to write one warning line and stop. There is no human in this system,
     * so a subject routed here left the flow permanently: measured on test-fiftieth, task UI Slice
     * Fd6672c6 sat `failed` and flagged with nothing in the factory able to move it - an absorbing state
     * with no outgoing edge. An obligation addressed to an agent that does not exist is not an obligation.
     *
     * The auditor's judgement is not second-guessed; only the consequence changes. Its reasoning is carried
     * verbatim, because a finding filed without its witness makes the next worker re-derive what the system
     * already knows.
     */
    /** The epic of the auditor's subject, which is a wishlist for one evidence kind and a task for the other. */
    private java.util.Optional<java.util.UUID> epicOfAuditorSubject(String subjectId) {
        java.util.UUID id;
        try {
            id = java.util.UUID.fromString(subjectId);
        } catch (Exception e) {
            return java.util.Optional.empty();
        }
        java.util.Optional<java.util.UUID> fromWishlist = wishlistRepository.findById(id)
                .map(WishlistEntity::getFeatureId)
                .filter(java.util.Objects::nonNull);
        if (fromWishlist.isPresent()) {
            return fromWishlist;
        }
        return taskRepository.findById(id)
                .map(com.eneik.production.models.persistence.TaskEntity::getFeatureId)
                .filter(java.util.Objects::nonNull);
    }

    private void fileUnresolvedSubjectAsScope(ProjectEntity project, AuditorDecision decision) {
        String marker = "subject " + decision.subjectId();
        boolean alreadyFiled = wishlistRepository
                .findByProjectIdAndStatus(project.getId(), WishlistStatus.pending).stream()
                .anyMatch(existing -> existing.getSource() == WishlistSource.auditor_unresolved
                        && existing.getContent() != null && existing.getContent().contains(marker));
        if (alreadyFiled) {
            return;
        }

        WishlistEntity wishlist = new WishlistEntity();
        wishlist.setProjectId(project.getId());
        wishlist.setTargetContext(TargetContext.PRODUCT_CODEBASE);
        wishlist.setSource(WishlistSource.auditor_unresolved);
        // 2026-08-23. Inherit the epic of whatever the auditor could not resolve, so the work this filing
        // produces belongs to the same feature as the thing it is unblocking. A feature closes when ITS
        // tasks close; scope filed without one compiles into a task that runs, merges, and moves no epic.
        // The subject is a wishlist id for an orphaned item and a task id for a dead dependency chain, so
        // both are tried and neither is assumed.
        epicOfAuditorSubject(decision.subjectId()).ifPresent(featureId -> {
            wishlist.setFeatureId(featureId);
            wishlist.setOriginFeatureId(featureId);
        });
        wishlist.setStatus(WishlistStatus.pending);
        wishlist.setLeanValue(LeanValue.essential);
        wishlist.setCynefinDomain("complicated");
        wishlist.setSourceRoleTag("BARCAN-TAG-00");
        wishlist.setContent("The operations auditor reached a subject it cannot resolve with the tools it "
                + "holds, and this factory has no human to hand it to.\n\n"
                + "The " + marker + " is stuck.\n\n"
                + "What the auditor found, in its own words - this is the evidence, not a summary of it:\n"
                + (decision.reasoning() == null || decision.reasoning().isBlank()
                        ? "(no reasoning recorded)" : decision.reasoning()) + "\n\n"
                + "Move that subject out of the state it is stuck in. Do not re-run the auditor and do not "
                + "restate the finding as new work: what blocks it is named above.");
        wishlist.setJtbd("When a subject is stuck in a state no automated tool can leave, I want the block "
                + "named above removed, so that work does not accumulate in a state with no exit.");
        wishlist.setAcceptanceCriteria("Given the subject named above, When this finding is delivered, Then "
                + "that subject is no longer in the state the auditor reported, and what changed is named.");
        wishlist.setDod("BARCAN-TAG-00: the named subject has left its stuck state, and the change that "
                + "moved it is identified in the pull request.");
        wishlistRepository.save(wishlist);

        log.warn("OpsAuditorService: unresolved subject {} of project {} filed as scope - {}",
                decision.subjectId(), project.getName(), decision.reasoning());
    }

    /**
     * Re-validates the precondition itself before acting (defense in depth) - the LLM's tool CHOICE is
     * trusted, its claim that a precondition holds is not. If the wishlist no longer matches the orphaned-
     * behind-failed-task shape (e.g. a fresh task was dispatched for it since the evidence was gathered),
     * this is a safe, logged no-op rather than a stale write.
     */
    private void dismissOrphanedWishlist(ProjectEntity project, AuditorDecision decision) {
        UUID wishlistId;
        try {
            wishlistId = UUID.fromString(decision.subjectId());
        } catch (Exception e) {
            log.warn("OpsAuditorService: dismissOrphanedWishlist called with invalid wishlistId '{}', ignored", decision.subjectId());
            return;
        }
        WishlistEntity wishlist = wishlistRepository.findById(wishlistId).orElse(null);
        if (wishlist == null || wishlist.getStatus() == WishlistStatus.dismissed) {
            return;
        }
        List<TaskEntity> derivedTasks = taskRepository.findBySourceWishlistIdIn(List.of(wishlistId));
        boolean stillOrphaned = !derivedTasks.isEmpty()
                && derivedTasks.stream().allMatch(t -> t.getStatus() == TaskStatus.failed);
        if (!stillOrphaned) {
            log.info("OpsAuditorService: skipped dismissOrphanedWishlist for {} - precondition no longer holds "
                    + "(re-verified at execution time, not just at evidence-gathering time)", wishlistId);
            return;
        }
        wishlist.setStatus(WishlistStatus.dismissed);
        wishlistRepository.save(wishlist);
        log.info("OpsAuditorService: dismissed orphaned wishlist {} for project {} - Gemini's reasoning: {}",
                wishlistId, project.getName(), decision.reasoning());
    }

    // Marker key stashed in a recovery task's own payload so hasOpenRecoveryTaskFor can find it again -
    // the identity link is "this task recovers that failed one", not anything the compiler or dispatch
    // pipeline needs to understand.
    private static final String RECOVERS_FAILED_TASK_ID_KEY = "recoversFailedTaskId";

    /**
     * Re-validates the precondition itself before acting (same defense-in-depth as dismissOrphanedWishlist):
     * the failed task must still be failed, still have no live replacement, and not already have an open
     * recovery task in flight. Copies role, featureId, and the ENTIRE original payload (including
     * ems_semantic_key) verbatim from the failed task - ClientDeliverableReadinessService.isDependencySatisfied
     * recognizes a replacement only by exact role+featureId+semantic-key match, so anything less than a
     * verbatim copy risks creating a task that merges but is never recognized as the fix.
     *
     * 2026-08-07 fix: wrapped in @Transactional + a project-row lock (same admission-mutex reasoning as
     * ProjectFlowService.dispatchFalsificationAudit) - the precondition check and the actual task creation
     * were not atomic, so two near-concurrent audit cycles on the same project could both pass the
     * precondition check before either committed and create two recovery tasks for the same failed root.
     * No network call happens in this method (the created task is just left `queued` for the normal
     * dispatch sweep to pick up later), so - unlike the two dispatch methods fixed alongside this one -
     * there's no separate "network call must happen outside the lock" concern here to split out.
     */
    @Transactional
    public boolean createTargetedRecoveryTask(ProjectEntity project, AuditorDecision decision) {
        if (mainHealthCircuitBreaker != null && mainHealthCircuitBreaker.isMainBroken(project)) {
            log.warn("OpsAuditorService: skipped createTargetedRecoveryTask for {} in project {} - reason=main_ci_red",
                    decision.subjectId(), project == null ? "<null>" : project.getName());
            return false;
        }
        UUID failedTaskId;
        try {
            failedTaskId = UUID.fromString(decision.subjectId());
        } catch (Exception e) {
            log.warn("OpsAuditorService: createTargetedRecoveryTask called with invalid subjectId '{}', ignored", decision.subjectId());
            return false;
        }
        projectRepository.lockProjectForUpdate(project.getId());
        TaskEntity failedTask = taskRepository.findById(failedTaskId).orElse(null);
        if (failedTask == null || failedTask.getStatus() != TaskStatus.failed) {
            log.info("OpsAuditorService: skipped createTargetedRecoveryTask for {} - precondition no longer holds "
                    + "(task not found or no longer failed)", failedTaskId);
            return false;
        }
        if (failedTask.getRole() == null || failedTask.getFeatureId() == null) {
            log.warn("OpsAuditorService: cannot create a recognizable recovery task for {} - original task is "
                    + "missing role or featureId, so no replacement could ever match it anyway", failedTaskId);
            return false;
        }
        if (readinessService.isDependencySatisfied(failedTask)) {
            log.info("OpsAuditorService: skipped createTargetedRecoveryTask for {} - a live replacement already exists "
                    + "(re-verified at execution time, not just at evidence-gathering time)", failedTaskId);
            return false;
        }
        List<TaskEntity> projectTasks = taskRepository.findByProjectIdOrderByCreatedAtDesc(project.getId());
        if (hasOpenRecoveryTaskFor(projectTasks, failedTask)) {
            log.info("OpsAuditorService: skipped createTargetedRecoveryTask for {} - a recovery task is already in flight", failedTaskId);
            return false;
        }

        // Pass 1 Operator directive (2026-12-22): NEVER clone a new TaskEntity UUID with "Recovery: " prefix.
        // Re-attempt strictly in-place inside the same task (max 2 attempts total); on exhaustion, transition
        // to blocked_escalation and notify Sovereign Ops directly.
        ObjectNode payload = objectMapper.createObjectNode();
        if (failedTask.getPayload() instanceof ObjectNode originalPayload) {
            payload.setAll(originalPayload);
        }
        int priorRecoveries = Math.max(0, payload.path(RECOVERY_ATTEMPTS_KEY).asInt(0));
        int nextAttemptNumber = priorRecoveries + 2; // Attempt #1 was the initial run that failed

        if (nextAttemptNumber > MAX_ATTEMPTS_PER_TASK) {
            payload.put(ESCALATION_STATE_KEY, BLOCKED_ESCALATION_VALUE);
            payload.put(ATTEMPT_NUMBER_KEY, MAX_ATTEMPTS_PER_TASK);
            payload.put("escalated_at", java.time.Instant.now().toString());
            payload.put("escalation_reason", decision.reasoning() == null ? "Max 2 attempts exhausted" : decision.reasoning());
            failedTask.setPayload(payload);
            failedTask.initializeStatus(TaskStatus.blocked);
            failedTask.setJulesDispatchStatus("blocked_escalation: max " + MAX_ATTEMPTS_PER_TASK
                    + " attempts exhausted; escalated to Sovereign Ops");
            taskRepository.save(failedTask);
            notifySovereignOpsEscalation(project, failedTask, MAX_ATTEMPTS_PER_TASK, decision.reasoning());
            log.warn("OpsAuditorService: task {} exhausted {}/{} attempts -> transitioned to blocked_escalation in project {}",
                    failedTaskId, MAX_ATTEMPTS_PER_TASK, MAX_ATTEMPTS_PER_TASK, project.getName());
            return false;
        }

        String sanitizedOriginalBrief = stripInheritedFlywayInstruction(failedTask.getDescription());
        String freshFlywayVersion = com.eneik.production.services.compiler.TechnicalLeadCompiler.reserveNextFlywayVersion();
        String freshFlywayBlock = com.eneik.production.services.compiler.TechnicalLeadCompiler.buildMandatoryFlywayInstruction(freshFlywayVersion);
        String originalFailureReason = failedTask.getJulesDispatchStatus() == null
                ? "(none recorded)" : failedTask.getJulesDispatchStatus();

        failedTask.setDescription("In-place retry attempt #" + nextAttemptNumber + "/" + MAX_ATTEMPTS_PER_TASK
                + " (same task UUID, escalated model tier).\n\n"
                + "Previous failure reason: " + originalFailureReason + "\n"
                + "Auditor reasoning: " + decision.reasoning() + "\n\n"
                + freshFlywayBlock + "\n\n"
                + "Original task brief:\n"
                + sanitizedOriginalBrief);
        payload.put(RECOVERY_ATTEMPTS_KEY, priorRecoveries + 1);
        payload.put(ATTEMPT_NUMBER_KEY, nextAttemptNumber);
        payload.put("last_failure_reason", originalFailureReason);
        failedTask.setPayload(payload);
        failedTask.initializeStatus(TaskStatus.queued);
        failedTask.setJulesDispatchStatus("queued for attempt #" + nextAttemptNumber + "/" + MAX_ATTEMPTS_PER_TASK);
        if (failedTask.getAcceptanceCriteria() == null) {
            failedTask.setAcceptanceCriteria("Given the goal of this task, When attempt #" + nextAttemptNumber
                    + " ends, Then the goal is met and the prior failure does not recur.");
        }
        taskRepository.save(failedTask);
        log.info("OpsAuditorService: re-queued task {} in-place for attempt #{}/{} (role={}, feature={}) in project {} "
                        + "- reasoning: {}",
                failedTaskId, nextAttemptNumber, MAX_ATTEMPTS_PER_TASK,
                failedTask.getRole().getTag(), failedTask.getFeatureId(),
                project.getName(), decision.reasoning());
        return true;
    }

    static boolean isEscalatedTask(TaskEntity task) {
        if (task == null || task.getPayload() == null) {
            return false;
        }
        return BLOCKED_ESCALATION_VALUE.equalsIgnoreCase(task.getPayload().path(ESCALATION_STATE_KEY).asText(""));
    }

    @FunctionalInterface
    public interface EscalationNotifier {
        void notifyEscalation(ProjectEntity project, TaskEntity task, int attempts, String reason);
    }

    private volatile EscalationNotifier escalationNotifier = this::postEscalationToBridge;

    public void setEscalationNotifier(EscalationNotifier escalationNotifier) {
        this.escalationNotifier = escalationNotifier != null ? escalationNotifier : this::postEscalationToBridge;
    }

    private void notifySovereignOpsEscalation(ProjectEntity project, TaskEntity task, int attempts, String reason) {
        try {
            escalationNotifier.notifyEscalation(project, task, attempts, reason);
        } catch (Exception e) {
            log.warn("OpsAuditorService: failed to send blocked_escalation notification for task {}: {}",
                    task != null ? task.getId() : "null", e.getMessage());
        }
    }

    private void postEscalationToBridge(ProjectEntity project, TaskEntity task, int attempts, String reason) {
        String bridgeBase = System.getenv().getOrDefault("SOVEREIGN_HOST_BRIDGE_URL", "http://host.docker.internal:8095/execute-agy");
        int idx = bridgeBase.indexOf("/execute-agy");
        String escalationUrl = (idx > 0 ? bridgeBase.substring(0, idx) : "http://host.docker.internal:8095")
                + "/api/factory/escalation";
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("task_id", task.getId() != null ? task.getId().toString() : "");
            body.put("project", project != null && project.getName() != null ? project.getName() : "unknown");
            body.put("title", task.getTitle() != null ? task.getTitle() : "Untitled task");
            body.put("attempts", attempts);
            body.put("reason", reason != null ? reason : "Max 2 attempts exhausted");
            body.put("role", task.getRole() != null ? task.getRole().getTag() : "");
            body.put("feature_id", task.getFeatureId() != null ? task.getFeatureId().toString() : "");

            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(2))
                    .build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(escalationUrl))
                    .timeout(java.time.Duration.ofSeconds(3))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            client.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            log.debug("OpsAuditorService: escalation webhook to {} skipped/failed: {}", escalationUrl, e.getMessage());
        }
    }

    static String buildRecoveryTitle(String originalTitle) {
        String base = originalTitle == null ? "" : originalTitle.trim();
        base = LEADING_RECOVERY_PREFIX.matcher(base).replaceFirst("").trim();
        if (base.isEmpty()) {
            base = "Unnamed task";
        }
        String title = RECOVERY_TITLE_PREFIX + base;
        if (title.length() > MAX_TASK_TITLE_LENGTH) {
            return title.substring(0, MAX_TASK_TITLE_LENGTH).trim();
        }
        return title;
    }

    static String stripInheritedFlywayInstruction(String description) {
        if (description == null || description.isBlank()) {
            return "";
        }
        return INHERITED_FLYWAY_BLOCK.matcher(description).replaceAll("").trim();
    }

    private void closeSupersededPullRequestsForFailedTask(ProjectEntity project, String subjectId) {
        if (gitHubPullRequestService == null || project == null || subjectId == null) {
            return;
        }
        try {
            UUID failedTaskId = UUID.fromString(subjectId);
            TaskEntity failedTask = taskRepository.findById(failedTaskId).orElse(null);
            if (failedTask == null) {
                return;
            }
            List<com.eneik.production.models.persistence.JulesSessionEntity> sessions = julesSessionRepository != null
                    ? julesSessionRepository.findByTaskId(failedTaskId)
                    : List.of();
            gitHubPullRequestService.closeOpenPullRequestsForTask(
                    project,
                    failedTask,
                    sessions,
                    "Superseded by OpsAuditor recovery task for failed task " + failedTaskId);
        } catch (Exception e) {
            log.warn("OpsAuditorService: failed to close PRs for superseded task {}: {}", subjectId, e.getMessage());
        }
    }
}
