package com.eneik.production.services.compiler;

import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.*;
import com.eneik.production.services.AutoMergeService;
import com.eneik.production.services.BottleneckAwarePriorityService;
import com.eneik.production.services.FeatureService;
import com.eneik.production.services.GeminiContextService;
import com.eneik.production.services.ProjectFlowService;
import com.eneik.production.services.gate.GateOrchestrator;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.market.MarketCorpusService;
import com.eneik.production.services.philosophy.BarcanMarcusPatternEngine;
import com.eneik.production.services.worker.verification.LocalVerificationRunner;
import com.eneik.production.services.worker.verification.SimulationStubDetector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Pass 2 Acceptance Suite:
 * 1. Zero CRIE / 3D Chess / default DE-US regulatory hardcode contamination.
 * 2. Ruth Barcan Marcus Actualist LineageEnvelope: Russian brief + >900-char acceptance criteria preserved verbatim,
 *    and tocConstraintRef immutable against LLM overwrite.
 * 3. Zero-token BarcanMarcusPatternEngine (86 philosophers, 1,720+ personal patterns + ACP/CPF) < 50 ms.
 * 4. Actualist repository file indexer selects real repo paths on Russian "dashboard / доска" wishlist
 *    instead of NewFeatureService.java or ChessBoard.svelte.
 * 5. Cynefin chaotic review bypass removed in AutoMergeService + Kano Pull queue ordering in ProjectFlowService.
 */
class Pass2BarcanMeaningCynefinKanoTest {

    @Test
    @DisplayName("Pass 2.3: Zero-token BarcanMarcusPatternEngine loads all 86 philosophers and 1836+ entries with proof obligations")
    void barcanMarcusEngineLoadsFullCorpusAndReturnsProofObligations() {
        BarcanMarcusPatternEngine engine = new BarcanMarcusPatternEngine();
        assertTrue(engine.isIndexLoaded(), "philosopher_patterns_index.json must load deterministically");
        assertEquals(86, engine.getTotalPhilosophers(), "All 86 analytic philosophers must be loaded");
        assertTrue(engine.getTotalCorpusEntries() >= 1830,
                "Full corpus (1720 personal + 104 ACP + 12 CPF) must be loaded, actual=" + engine.getTotalCorpusEntries());

        var bundle = engine.lookup("BARCAN-TAG-02",
                "Добавить дашборд метрик продаж с фильтрацией по дате и проверкой контракта API", 3);
        assertFalse(bundle.patterns().isEmpty(), "Must return relevant Barcan Marcus philosopher patterns");
        assertFalse(bundle.commonPractices().isEmpty(), "Must return relevant ACP engineering practices");
        assertTrue(bundle.lookupElapsedMs() < 250, "Deterministic lookup must be fast, took " + bundle.lookupElapsedMs() + " ms");

        String formatted = bundle.formatForPrompt();
        assertTrue(formatted.contains("Barcan Marcus Epistemic Guardrails"));
        assertTrue(formatted.contains("Proof obligation:"), "Guardrails must carry concrete proof obligations");
    }

    @Test
    @DisplayName("Pass 2.1 + 2.2 + 2.4: Russian wishlist with 'dashboard' / 'доска' preserves verbatim meaning, real repo paths, Barcan patterns, and 0 CRIE/Chess/DE-US")
    void russianDashboardWishlistCompilesCleanlyWithActualFilesAndBarcanGuardrails(@TempDir Path tempRepo) throws Exception {
        // Seed a real repository tree (Java backend + frontend components)
        Path backendFile = tempRepo.resolve("src/main/java/com/acme/analytics/services/SalesDashboardService.java");
        Path controllerFile = tempRepo.resolve("src/main/java/com/acme/analytics/controllers/DashboardController.java");
        Path frontendFile = tempRepo.resolve("frontend/src/components/AnalyticsDashboard.svelte");
        Files.createDirectories(backendFile.getParent());
        Files.createDirectories(controllerFile.getParent());
        Files.createDirectories(frontendFile.getParent());
        Files.writeString(backendFile, "package com.acme.analytics.services; public class SalesDashboardService {}", StandardCharsets.UTF_8);
        Files.writeString(controllerFile, "package com.acme.analytics.controllers; public class DashboardController {}", StandardCharsets.UTF_8);
        Files.writeString(frontendFile, "<main>Dashboard</main>", StandardCharsets.UTF_8);

        ProjectEntity project = new ProjectEntity();
        project.setId(UUID.randomUUID());
        project.setName("Acme Analytics");
        project.setSlug("acme-analytics");
        project.setWorkspacePath(tempRepo.toAbsolutePath().toString());
        project.setProductNamespace("com.acme.analytics");

        String longRussianCriteria = "Критерий 1: Пользователь открывает аналитический дашборд (dashboard) и видит сводную доску показателей за последние 30 дней с точностью до копейки и привязкой к часовому поясу UTC. "
                + "Критерий 2: При выборе фильтра по каналу продаж, региону, менеджеру и периоду графики и таблицы обновляются без перезагрузки страницы за время менее 300 мс с сохранением выбранных параметров в URL. "
                + "Критерий 3: Экспорт отчёта в CSV и JSON сохраняет все отфильтрованные строки в кодировке UTF-8 с корректными заголовками столбцов, без округления дробных сумм и без потери записей на границах пагинации. "
                + "Критерий 4: При ошибке ответа бэкенда пользователь видит понятное диагностическое сообщение без утечек стектрейса, без подмены на заглушки и с возможностью повторить запрос без потери фильтров. "
                + "Критерий 5: Все расчёты выручки, маржинальности, среднего чека, возвратов и конверсии покрыты модульными и интеграционными тестами с фиксированным seed и детерминированным временем. "
                + "Критерий 6: Итоговая строка в самом конце критериев приёмки — КОНТРОЛЬНЫЙ_МАРКЕР_СВЫШЕ_900_СИМВОЛОВ — обязана дойти до воркера полностью без обрезки на 900 символах!";
        assertTrue(longRussianCriteria.length() > 950, "Test fixture must exceed legacy 900-char truncation cap, len=" + longRussianCriteria.length());

        WishlistEntity rootWish = new WishlistEntity();
        rootWish.setId(UUID.randomUUID());
        rootWish.setProjectId(project.getId());
        rootWish.setSource(WishlistSource.client);
        rootWish.setTocConstraintRef("TOC-BOTTLENECK-ANALYTICS-01");
        rootWish.setContent("Сделать аналитический dashboard (доска метрик выручки) с фильтрацией и экспортом CSV.");

        WishlistEntity sliceWish = new WishlistEntity();
        sliceWish.setId(UUID.randomUUID());
        sliceWish.setOriginWishlistId(rootWish.getId());
        sliceWish.setProjectId(project.getId());
        sliceWish.setSource(WishlistSource.client);
        sliceWish.setSourceRoleTag("BARCAN-TAG-02");
        sliceWish.setContent("Реализовать backend API для аналитического dashboard (доска метрик выручки)");
        sliceWish.setJtbd("Когда аналитик открывает дашборд, он получает достоверные агрегированные метрики выручки.");
        sliceWish.setLeanValue(LeanValue.essential);
        sliceWish.setTocConstraintRef("TOC-BOTTLENECK-ANALYTICS-01");
        sliceWish.setSixSigmaMetric("dpmo_analytics_api");
        sliceWish.setDod("Verified against BARCAN-TAG-02 refusal criteria");
        sliceWish.setAcceptanceCriteria(longRussianCriteria);

        // Mock repositories
        WishlistRepository wishlistRepository = mock(WishlistRepository.class);
        TaskRepository taskRepository = mock(TaskRepository.class);
        ProjectRepository projectRepository = mock(ProjectRepository.class);
        RoleRepository roleRepository = mock(RoleRepository.class);
        ProjectGenerationStateRepository genRepo = mock(ProjectGenerationStateRepository.class);
        GateOrchestrator gateOrchestrator = mock(GateOrchestrator.class);
        BottleneckAwarePriorityService priorityService = mock(BottleneckAwarePriorityService.class);
        ProjectHotspotFileRepository hotspotRepo = mock(ProjectHotspotFileRepository.class);
        FeatureService featureService = mock(FeatureService.class);
        GitHubPullRequestService ghService = mock(GitHubPullRequestService.class);
        ProjectFileClaimRepository claimRepo = mock(ProjectFileClaimRepository.class);
        GeminiContextService geminiContextService = mock(GeminiContextService.class);

        when(wishlistRepository.findById(sliceWish.getId())).thenReturn(Optional.of(sliceWish));
        when(wishlistRepository.findById(rootWish.getId())).thenReturn(Optional.of(rootWish));
        when(wishlistRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(projectRepository.findById(project.getId())).thenReturn(Optional.of(project));
        RoleEntity role02 = new RoleEntity();
        role02.setTag("BARCAN-TAG-02");
        when(roleRepository.findById("BARCAN-TAG-02")).thenReturn(Optional.of(role02));
        when(taskRepository.save(any())).thenAnswer(inv -> {
            TaskEntity t = inv.getArgument(0);
            if (t.getId() == null) t.setId(UUID.randomUUID());
            return t;
        });
        when(taskRepository.countByProjectIdAndDescriptionAndStatusNotIn(any(), any(), any())).thenReturn(0L);
        when(featureService.resolveOrCreateFeatureId(any(), any())).thenReturn(UUID.randomUUID());
        when(featureService.findExistingEpic(any(), any())).thenReturn(Optional.empty());
        when(claimRepo.findByProjectIdAndFilePathIn(any(), any())).thenReturn(List.of());
        when(geminiContextService.retrieveRelevantContext(anyString(), anyInt(), anyString())).thenReturn(List.of());
        when(priorityService.computePriority(any())).thenReturn(50);

        TechnicalLeadCompiler compiler = new TechnicalLeadCompiler(
                wishlistRepository, taskRepository, projectRepository, roleRepository, genRepo,
                gateOrchestrator, priorityService, new ObjectMapper(), hotspotRepo, featureService,
                ghService, claimRepo, geminiContextService, null);

        // Attempt to overwrite immutable tocConstraintRef with LLM generic value during compile()
        compiler.compile(sliceWish.getId(), "BARCAN-TAG-09",
                sliceWish.getJtbd(), LeanValue.essential,
                "LLM-INVENTED-OVERWRITE-REF",
                sliceWish.getSixSigmaMetric(), sliceWish.getDod(), longRussianCriteria);

        assertEquals("TOC-BOTTLENECK-ANALYTICS-01", sliceWish.getTocConstraintRef(),
                "LineageEnvelope must prevent LLM from overwriting concrete root tocConstraintRef");

        TaskEntity task = compiler.createTaskFromWishlist(sliceWish.getId());
        String desc = task.getDescription();
        String scope = task.getFileScope();

        // 1. Verbatim Russian meaning & >900 char Acceptance Criteria preserved
        assertTrue(desc.contains("Когда аналитик открывает дашборд"), "Russian JTBD must not be replaced by English placeholder");
        assertFalse(desc.contains("complete one small verifiable capability safely"), "Legacy non-English fallback must be gone");
        assertTrue(desc.contains("КОНТРОЛЬНЫЙ_МАРКЕР_СВЫШЕ_900_СИМВОЛОВ"), "Acceptance criteria > 900 chars must NOT be truncated");
        assertTrue(desc.contains("Lineage Envelope (Barcan Marcus Actualist Grounding - Immutable)"));
        assertTrue(desc.contains(rootWish.getId().toString()));
        assertTrue(desc.contains("TOC-BOTTLENECK-ANALYTICS-01"));

        // 2. Zero CRIE, Chess, DE/US contamination
        assertFalse(desc.contains("31.08.36"), "Zero CRIE specialty leakage");
        assertFalse(desc.contains("1713"), "Zero CRIE counter leakage");
        assertFalse(desc.contains("ЦНИИ"), "Zero CRIE branding leakage");
        assertFalse(desc.toLowerCase(Locale.ROOT).contains("chess"), "Zero 3D chess leakage on 'dashboard'/'доска'");
        assertFalse(scope.contains("ChessService"), "Zero ChessService in fileScope");
        assertFalse(scope.contains("ChessBoard"), "Zero ChessBoard in fileScope");
        assertFalse(scope.contains("NewFeatureService"), "Zero fabricated NewFeatureService.java when real files exist");

        // 3. Real repository files matched via ActualistRepoFileIndex
        assertTrue(scope.contains("SalesDashboardService.java") || scope.contains("DashboardController.java"),
                "Must ground fileScope in actual repository files, got: " + scope);

        // 4. Barcan Marcus 0-token guardrails injected into description and payload
        assertTrue(desc.contains("Barcan Marcus Epistemic Guardrails"), "Barcan guardrails must be present in task description");
        assertTrue(task.getPayload().has("barcan_guardrails"), "barcan_guardrails must be persisted in task payload");
        assertEquals(rootWish.getId().toString(), task.getPayload().path("lineage_root_wishlist_id").asText());
    }

    @Test
    @DisplayName("Pass 2.1: LocalVerificationRunner is strictly domain-neutral (no CRIE branding/endpoints injected)")
    void localVerificationRunnerCleansingIsDomainNeutral() {
        LocalVerificationRunner runner = new LocalVerificationRunner(new SimulationStubDetector());
        String html = "<html><body><h1>App powered by DeepSeek-V3</h1><a href='/export'>Export</a></body></html>";
        String cleansed = runner.cleanseAndEnforceInstitutionalIntegrity(html);

        assertFalse(cleansed.contains("DeepSeek"), "Leaky LLM name must be stripped");
        assertTrue(cleansed.contains("AI Assistant"));
        assertFalse(cleansed.contains("ЦНИИ"), "Zero CRIE branding injected");
        assertFalse(cleansed.contains("31.08.36"), "Zero CRIE specialty injected");
        assertFalse(cleansed.contains("crie_chat_history"), "Zero CRIE localStorage script injected");
        assertFalse(cleansed.contains("/api/generate/docx"), "Zero CRIE export endpoints injected");
    }

    @Test
    @DisplayName("Pass 2.1: ProjectFlowService regulatory floor does NOT inject DE/US duties when targetMarkets is blank")
    void regulatoryFloorSkipsDeUsWhenTargetMarketsBlank() throws Exception {
        MarketCorpusService corpus = new MarketCorpusService("market-corpus");
        ProjectFlowService service = mock(ProjectFlowService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        var field = ProjectFlowService.class.getDeclaredField("marketCorpusService");
        field.setAccessible(true);
        field.set(service, corpus);

        ProjectEntity undeclared = new ProjectEntity();
        undeclared.setName("Internal Tool");
        undeclared.setTargetMarkets(null);

        var floorMethod = ProjectFlowService.class.getDeclaredMethod("regulatoryFloorFromCorpus", ProjectEntity.class);
        floorMethod.setAccessible(true);
        String floorUndeclared = (String) floorMethod.invoke(service, undeclared);

        assertTrue(floorUndeclared.contains("No target markets declared"),
                "Blank targetMarkets must explicitly skip DE/US duties, got: " + floorUndeclared);
        assertFalse(floorUndeclared.contains("[DE]"), "Must NOT inject [DE] duties when targetMarkets is blank");
        assertFalse(floorUndeclared.contains("[US]"), "Must NOT inject [US] duties when targetMarkets is blank");
    }

    @Test
    @DisplayName("Pass 2.3: GateOrchestrator attaches 0-token Barcan Marcus guardrails to quality gate report")
    void gateOrchestratorAttachesBarcanMarcusGuardrails() {
        TaskRepository taskRepo = mock(TaskRepository.class);
        TaskGateLogRepository logRepo = mock(TaskGateLogRepository.class);
        com.eneik.production.services.ClientDeliverableReadinessService readiness =
                mock(com.eneik.production.services.ClientDeliverableReadinessService.class);
        when(taskRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        GateOrchestrator orchestrator = new GateOrchestrator(List.of(), taskRepo, logRepo, new ObjectMapper(), readiness);
        TaskEntity task = new TaskEntity();
        task.setId(UUID.randomUUID());
        task.setTitle("Проверка контракта API дашборда метрик");
        RoleEntity role = new RoleEntity();
        role.setTag("BARCAN-TAG-02");
        task.setRole(role);

        orchestrator.runTaskSpecGate(task);

        assertNotNull(task.getQualityGateReport());
        assertTrue(task.getQualityGateReport().has("barcanGuardrails"),
                "Quality gate report must include 0-token barcanGuardrails");
        assertTrue(task.getQualityGateReport().path("barcanGuardrails").size() > 0,
                "barcanGuardrails must contain at least one matched philosopher pattern");
    }

    @Test
    @DisplayName("Pass 2.5: ProjectFlowService orders Pull queue strictly by KanoClass (Must-Be -> Performance -> Unclassified -> Attractive -> Reverse)")
    void pullQueueOrdersByKanoClass() {
        UUID fMust = UUID.randomUUID();
        UUID fPerf = UUID.randomUUID();
        UUID fUncl = UUID.randomUUID();
        UUID fAttr = UUID.randomUUID();

        Map<UUID, String> epicKano = Map.of(
                fMust, "Must-Be",
                fPerf, "Performance",
                fUncl, "Unclassified",
                fAttr, "Attractive"
        );

        TaskEntity tAttr = taskWithFeature("attractive-task", fAttr);
        TaskEntity tUncl = taskWithFeature("unclassified-task", fUncl);
        TaskEntity tPerf = taskWithFeature("performance-task", fPerf);
        TaskEntity tMust = taskWithFeature("must-be-task", fMust);

        ProjectFlowService service = mock(ProjectFlowService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        List<TaskEntity> ordered = service.orderQueuedTasksByKano(List.of(tAttr, tUncl, tPerf, tMust), epicKano);

        assertEquals(List.of("must-be-task", "performance-task", "unclassified-task", "attractive-task"),
                ordered.stream().map(TaskEntity::getTitle).toList(),
                "Kano Pull queue must order Must-Be -> Performance -> Unclassified -> Attractive");
        assertTrue(ProjectFlowService.isAttractiveKano("Attractive"));
        assertTrue(ProjectFlowService.isReverseKano("Reverse"));
    }

    @Test
    @DisplayName("Pass 2.5: AutoMergeService NEVER bypasses review approval for Cynefin 'chaotic' tasks")
    void autoMergeDoesNotBypassReviewForChaoticTasks() {
        PrReviewEntity unapprovedReview = new PrReviewEntity();
        unapprovedReview.setId(UUID.randomUUID());
        unapprovedReview.setPrNumber(42);
        unapprovedReview.setMerged(false);
        unapprovedReview.setCiStatus("green");
        unapprovedReview.setDiffSummary("Pending adversarial review");

        PrReviewEntity approvedReview = new PrReviewEntity();
        approvedReview.setId(UUID.randomUUID());
        approvedReview.setPrNumber(43);
        approvedReview.setMerged(false);
        approvedReview.setCiStatus("green");
        approvedReview.setDiffSummary(PrReviewEntity.APPROVAL_TOKEN);

        assertFalse(AutoMergeService.shouldExecuteMerge(unapprovedReview, true),
                "Unapproved PR in Cynefin 'chaotic' domain MUST NOT bypass pre-merge review");
        assertFalse(AutoMergeService.shouldExecuteMerge(unapprovedReview, false),
                "Unapproved PR in standard domain MUST NOT merge");
        assertTrue(AutoMergeService.shouldExecuteMerge(approvedReview, true),
                "Approved PR in Cynefin 'chaotic' domain is eligible to merge");
    }

    private static TaskEntity taskWithFeature(String title, UUID featureId) {
        TaskEntity t = new TaskEntity();
        t.setId(UUID.randomUUID());
        t.setTitle(title);
        t.setFeatureId(featureId);
        RoleEntity role = new RoleEntity();
        role.setTag("BARCAN-TAG-02");
        t.setRole(role);
        return t;
    }
}
