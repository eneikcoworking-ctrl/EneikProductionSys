package com.eneik.production.services;

import com.eneik.production.kaizen.service.KaizenService;
import com.eneik.production.models.persistence.*;
import com.eneik.production.repositories.ClientRuntimeObservationRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.repositories.TaskRepository;
import com.eneik.production.repositories.WishlistRepository;
import com.eneik.production.services.compiler.ContractSkeletonExtractor;
import com.eneik.production.services.design.DesignDriftMonitorService;
import com.eneik.production.services.github.GitHubPullRequestService;
import com.eneik.production.services.judgment.BlindAdversarialJudgeService;
import com.eneik.production.services.runtime.ClientRuntimeObservabilityService;
import com.eneik.production.services.runtime.ProductCapabilityService;
import com.eneik.production.services.runtime.ProductLaunchabilityService;
import com.eneik.production.services.runtime.RuntimeLauncherClient;
import com.eneik.production.services.settings.SystemSettingsService;
import com.eneik.production.services.toc.LaunchabilityConstraintService;
import com.eneik.production.services.worker.agy.LocalAgyCliClient;
import com.eneik.production.services.worker.agy.LocalAgyCommandBuilder;
import com.eneik.production.services.worker.agy.LocalAgyOutputParser;
import com.eneik.production.services.worker.deepseek.DeepSeekResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Pass 6.6 Falsification Suite (Carbon Acceptance Findings #1, #2, #4, #5):
 * - #2: RuntimeLauncherClient.healthcheck enables run_boundary_smoke=true & ClientRuntimeObservabilityService
 *       treats BOUNDARY_SMOKE_5XX as unhealthy; ProductLaunchabilityService defers runtime_observability_gap
 *       while planned Build Pipeline / Docker task is open.
 * - #4: LocalAgyCliClient records actual model returned by bridge (preventing judgeModel == authorModel)
 *       and passes modelPreEscalated=true to avoid double +1 rung shift.
 * - #5: ContractSkeletonExtractor LRU cache byte accounting has zero drift on eviction/replacement.
 */
class Pass66AcceptanceFixesTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        ContractSkeletonExtractor.clearCache();
    }

    @Test
    void runtimeLauncherHealthcheckSendsRunBoundarySmokeTrueAndObservabilityMarks5xxUnhealthy() throws Exception {
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/healthcheck", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(objectMapper.readTree(body));
            ObjectNode resp = objectMapper.createObjectNode();
            resp.put("status_code", 200);
            resp.put("latency_ms", 18);
            resp.put("boundary_smoke_passed", false);
            resp.put("error", "BOUNDARY_SMOKE_5XX: 1 HTTP 5xx server error(s) detected");
            byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            RuntimeLauncherClient realClient = new RuntimeLauncherClient(new RestTemplateBuilder(), baseUrl);

            RuntimeLauncherClient.HealthCheckResult hc = realClient.healthcheck("http://localhost:18080/health");
            assertEquals(1, received.size());
            assertTrue(received.get(0).path("run_boundary_smoke").asBoolean(false),
                    "healthcheck must send run_boundary_smoke=true to wire /boundary-smoke automatically");
            assertEquals(200, hc.statusCode());
            assertEquals(Boolean.FALSE, hc.boundarySmokePassed());
            assertNotNull(hc.error());
            assertTrue(hc.error().contains("BOUNDARY_SMOKE_5XX"));

            // Verify ClientRuntimeObservabilityService treats BOUNDARY_SMOKE_5XX as unhealthy even when HTTP /health == 200
            ClientRuntimeObservationRepository obsRepo = mock(ClientRuntimeObservationRepository.class);
            RuntimeLauncherClient mockClient = mock(RuntimeLauncherClient.class);
            SystemSettingsService settings = mock(SystemSettingsService.class);
            KaizenService kaizen = mock(KaizenService.class);
            DesignDriftMonitorService drift = mock(DesignDriftMonitorService.class);
            ProjectRepository projRepo = mock(ProjectRepository.class);
            TaskRepository taskRepo = mock(TaskRepository.class);
            ProductCapabilityService capSvc = mock(ProductCapabilityService.class);
            LaunchabilityConstraintService constraintSvc = mock(LaunchabilityConstraintService.class);

            when(mockClient.launch(anyString(), anyString(), anyString())).thenReturn(
                    new RuntimeLauncherClient.LaunchResult(true, 1200L, null, 18080, true, "abc1234"));
            when(mockClient.healthcheck(anyString())).thenReturn(hc);
            when(obsRepo.save(any(ClientRuntimeObservationEntity.class))).thenAnswer(inv -> inv.getArgument(0));
            when(obsRepo.findByProjectIdOrderByObservedAtDesc(any(UUID.class))).thenReturn(List.of());

            ClientRuntimeObservabilityService obsService = new ClientRuntimeObservabilityService(
                    obsRepo, mockClient, settings, kaizen, drift, projRepo, taskRepo, capSvc, constraintSvc);

            ProjectEntity project = new ProjectEntity();
            project.setId(UUID.randomUUID());
            project.setSlug("smoke-test");
            project.setRepositoryUrl("https://github.com/eneikdru/smoke-test");
            project.setDefaultBranch("main");

            ClientRuntimeObservationEntity obs = obsService.observeOnce(project);
            assertNotNull(obs);
            assertTrue(obs.getErrorText().contains("BOUNDARY_SMOKE_5XX"));
            verify(constraintSvc, times(1)).ensureOpen(eq(project), contains("BOUNDARY_SMOKE_5XX"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void productLaunchabilityDefersRuntimeObservabilityGapWhilePlannedBuildPipelineTaskIsOpen() {
        ProjectRepository projRepo = mock(ProjectRepository.class);
        WishlistRepository wlRepo = mock(WishlistRepository.class);
        GitHubPullRequestService ghSvc = mock(GitHubPullRequestService.class);
        ClientDeliverableReadinessService readinessSvc = mock(ClientDeliverableReadinessService.class);
        TaskRepository taskRepo = mock(TaskRepository.class);

        UUID projectId = UUID.randomUUID();
        ProjectEntity project = new ProjectEntity();
        project.setId(projectId);
        project.setDefaultBranch("main");

        var readiness = mock(ClientDeliverableReadinessService.Readiness.class);
        when(readiness.mergedDeliverables()).thenReturn(1);
        when(readinessSvc.computeForProject(projectId)).thenReturn(readiness);
        when(ghSvc.fetchFileContent(project, "main", "docker-compose.yml")).thenReturn(Optional.empty());

        TaskEntity openDockerTask = new TaskEntity();
        openDockerTask.setId(UUID.randomUUID());
        openDockerTask.setTitle("Build Pipeline: Dockerfile and CI");
        openDockerTask.setFileScope("[\"Dockerfile\", \".github/workflows/ci.yml\"]");
        openDockerTask.setStatus(TaskStatus.queued);
        when(taskRepo.findByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(List.of(openDockerTask));

        ProductLaunchabilityService selfProxy = mock(ProductLaunchabilityService.class);
        ProductLaunchabilityService svc = new ProductLaunchabilityService(
                projRepo, wlRepo, ghSvc, readinessSvc, selfProxy);
        svc.setTaskRepository(taskRepo);

        svc.checkOnce(project);

        // Must NOT trigger recordLaunchabilityResult / runtime_observability_gap while Build Pipeline task is still queued
        verify(selfProxy, never()).recordLaunchabilityResult(any(), anyBoolean(), any(), anyBoolean());
        assertNull(project.getLaunchabilityCheckedAt());

        // Once the Build Pipeline task completes, checkOnce proceeds normally
        openDockerTask.setStatus(TaskStatus.done);
        svc.checkOnce(project);
        verify(selfProxy, times(1)).recordLaunchabilityResult(eq(projectId), eq(false), isNull(), eq(false));
    }

    @Test
    void localAgyCliClientRecordsActualBridgeModelAndSendsModelPreEscalatedFlag() throws Exception {
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/execute-agy", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(objectMapper.readTree(body));

            ObjectNode resp = objectMapper.createObjectNode();
            resp.put("exitCode", 0);
            resp.put("stdout", "{\"summary\":\"fixed\",\"files\":[{\"path\":\"app/server.py\",\"content\":\"print(1)\"}]}");
            resp.put("stderr", "");
            // Simulate bridge cascade fallback from Neon (High) -> Carbon (Medium)
            resp.put("provider", "agy:Gemini Carbon (Medium)");
            resp.put("modelUsed", "Gemini Carbon (Medium)");
            resp.put("promptTokens", 12000);
            resp.put("completionTokens", 800);
            resp.put("cachedTokens", 5000);
            resp.put("tokensUsed", 12800);
            byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        try {
            LocalAgyCliClient client = new LocalAgyCliClient(
                    new LocalAgyCommandBuilder(), new LocalAgyOutputParser(), null);
            // Use reflection to invoke package-private configureBridgeForTesting & force bridge path
            var cfg = LocalAgyCliClient.class.getDeclaredMethod(
                    "configureBridgeForTesting", List.class, Duration.class, Duration.class);
            cfg.setAccessible(true);
            cfg.invoke(client, List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/execute-agy"),
                    Duration.ofSeconds(5), Duration.ofSeconds(15));

            var callMethod = LocalAgyCliClient.class.getDeclaredMethod(
                    "callHostBridge", String.class, String.class, String.class, int.class, int.class, String.class);
            callMethod.setAccessible(true);
            LocalAgyCliClient.ProcessResult res = (LocalAgyCliClient.ProcessResult) callMethod.invoke(
                    client, "remotecli3", "Gemini 4 Neon (High)", "prompt", 60, 2, "task-1");

            assertEquals(1, received.size());
            assertTrue(received.get(0).path("modelPreEscalated").asBoolean(false),
                    "Java must signal modelPreEscalated=true so bridge does not double-shift rank");
            assertFalse(received.get(0).path("escalate").asBoolean(true));
            assertEquals("Gemini Carbon (Medium)", res.actualModel());

            // Verify BlindAdversarialJudge strictly outranks the actual author model (Carbon Medium -> Carbon High)
            String judgeModel = BlindAdversarialJudgeService.resolveJudgeModelForAuthor(res.actualModel(), false);
            assertEquals(BlindAdversarialJudgeService.MODEL_CARBON_HIGH, judgeModel);
            assertNotEquals(res.actualModel(), judgeModel);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void contractSkeletonCacheHasZeroByteDriftOnReplacementOfTinyGraphs() {
        // Repeatedly cache tiny empty graphs whose estimatedBytes() < 256 under the same key via extractForWorkspace
        Map<String, String> emptyRepo = Map.of();
        var g1 = ContractSkeletonExtractor.buildGraphFromMap("tiny-repo", "sha1", emptyRepo);
        assertTrue(g1.estimatedBytes() < 256L, "Empty graph should trigger the 256L minimum floor");

        // Use reflection to call putInCache repeatedly with same key and check currentCacheBytes stays exact (256L)
        assertDoesNotThrow(() -> {
            var put = ContractSkeletonExtractor.class.getDeclaredMethod(
                    "putInCache", String.class, ContractSkeletonExtractor.RepoContractGraph.class);
            put.setAccessible(true);
            for (int i = 0; i < 20; i++) {
                put.invoke(null, "tiny-repo@sha1", g1);
            }
        });
        assertEquals(256L, ContractSkeletonExtractor.getCacheBytes(),
                "Repeated replacement of tiny graph must NOT drift currentCacheBytes upward");
    }
}
