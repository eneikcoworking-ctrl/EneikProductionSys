package com.eneik.production.services;

import com.eneik.production.dto.ProjectDto;
import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.repositories.ProjectHotspotFileRepository;
import com.eneik.production.repositories.ProjectRepository;
import com.eneik.production.services.projectfactory.GitHubProjectFactoryClient;
import com.eneik.production.services.projectfactory.GitHubProvisioningResult;
import com.eneik.production.services.projectfactory.LinearProjectFactoryClient;
import com.eneik.production.services.projectfactory.LinearProvisioningResult;
import com.eneik.production.services.projectfactory.ProjectFactoryResult;
import com.eneik.production.services.projectfactory.ProjectFactoryService;
import com.eneik.production.services.projectfactory.ProjectWorkspaceFactoryService;
import com.eneik.production.services.projectfactory.WorkspaceArtifacts;
import com.eneik.production.services.projectfactory.WorkspaceProvisioningResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Popperian falsification harness for Work Order #15 (Mechanism #17, D003/D002/D008):
 * - Barrier 15-1 (D003 Contract Drift): real H2 + Flyway V1..V149 accepts 901+ and 4096+ char
 *   github_repository_status / linear_project_status without SQL 22001, preserving full diagnostics
 *   in factory_report and safely bounding column values.
 * - Barrier 15-2 (D002 Double-Fault Guard): ProjectFlowService.createProject catch block never
 *   double-faults when provisioning or initial save fails, reliably persisting factory_status='provision_failed'.
 */
@SpringBootTest
@ActiveProfiles("test")
class ProjectProvisioningStatusContractTest {

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectFlowService projectFlowService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("Barrier 15-1 (D003): V149 widens status columns to 4096 and persists 901+ and 4096+ statuses without SQL 22001")
    void v149PersistsLongAndOversizedProvisioningStatusesWithoutSql22001() {
        Integer githubColLen = jdbcTemplate.queryForObject(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE UPPER(TABLE_NAME) = 'PROJECTS' AND UPPER(COLUMN_NAME) = 'GITHUB_REPOSITORY_STATUS'",
                Integer.class);
        Integer linearColLen = jdbcTemplate.queryForObject(
                "SELECT CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE UPPER(TABLE_NAME) = 'PROJECTS' AND UPPER(COLUMN_NAME) = 'LINEAR_PROJECT_STATUS'",
                Integer.class);
        assertThat(githubColLen).isGreaterThanOrEqualTo(4096);
        assertThat(linearColLen).isGreaterThanOrEqualTo(4096);

        // Case 1: 950-char status (exceeds legacy VARCHAR(512), reproducing the 901-char eneik-factory-v2 failure)
        String warning950 = "created_with_webhook_warning: " + "W".repeat(920);
        String linear950 = "linear_warning: " + "L".repeat(934);
        assertThat(warning950.length()).isEqualTo(950);

        ProjectEntity p950 = new ProjectEntity();
        p950.setName("wo15-950-" + UUID.randomUUID().toString().substring(0, 6));
        p950.setSlug("wo15-950-" + UUID.randomUUID().toString().substring(0, 6));
        p950.setRepositoryName(p950.getSlug());
        p950.setRepositoryUrl("https://github.com/eneikdru/" + p950.getSlug());
        p950.setRepoUrl("https://github.com/eneikdru/" + p950.getSlug());
        p950.setGithubRepositoryId("1476742914");
        p950.setGithubRepositoryStatus(warning950);
        p950.setLinearProjectStatus(linear950);
        p950.setFactoryStatus("ready_with_warnings");
        p950.setStatus(ProjectStatus.active);

        ProjectEntity saved950 = projectRepository.saveAndFlush(p950);
        assertThat(saved950.getRepositoryUrl()).isEqualTo("https://github.com/eneikdru/" + p950.getSlug());
        assertThat(saved950.getRepoUrl()).isEqualTo("https://github.com/eneikdru/" + p950.getSlug());
        assertThat(saved950.getFactoryStatus()).isEqualTo("ready_with_warnings");
        assertThat(saved950.getGithubRepositoryStatus()).isEqualTo(warning950);
        assertThat(saved950.getLinearProjectStatus()).isEqualTo(linear950);

        // Case 2: 5200-char status (> VARCHAR(4096)) via ProjectFactoryService -> safely truncated for column, full in report
        String warning5200 = "created_with_webhook_warning: " + "X".repeat(5170);
        assertThat(warning5200.length()).isGreaterThan(4096);

        ProjectWorkspaceFactoryService wsMock = mock(ProjectWorkspaceFactoryService.class);
        GitHubProjectFactoryClient ghMock = mock(GitHubProjectFactoryClient.class);
        LinearProjectFactoryClient linMock = mock(LinearProjectFactoryClient.class);
        ProjectHotspotFileRepository hotspotMock = mock(ProjectHotspotFileRepository.class);
        WorkspaceArtifacts artifacts = new WorkspaceArtifacts("readme", "env", "ci", "brief");

        ProjectEntity p5200 = new ProjectEntity();
        p5200.setName("wo15-5200-" + UUID.randomUUID().toString().substring(0, 6));
        p5200.setSlug("wo15-5200-" + UUID.randomUUID().toString().substring(0, 6));
        p5200.setRepositoryName(p5200.getSlug());
        p5200.setStatus(ProjectStatus.active);
        p5200 = projectRepository.saveAndFlush(p5200);

        when(wsMock.provision(p5200)).thenReturn(new WorkspaceProvisioningResult("/tmp/wo15", artifacts, "ready"));
        when(ghMock.provision(p5200, artifacts)).thenReturn(new GitHubProvisioningResult(
                warning5200,
                "https://github.com/eneikdru/" + p5200.getSlug(),
                "999001",
                List.of("webhook warning"),
                List.of()));
        when(linMock.provision(p5200, "https://github.com/eneikdru/" + p5200.getSlug()))
                .thenReturn(new LinearProvisioningResult("skipped: " + "Y".repeat(4500), null, null));
        when(hotspotMock.save(any())).thenAnswer(inv -> inv.getArgument(0));

        ProjectFactoryService factoryService = new ProjectFactoryService(wsMock, ghMock, linMock, objectMapper, hotspotMock);
        ProjectFactoryResult result = factoryService.provision(p5200);

        assertThat(result.githubRepositoryStatus().length()).isLessThanOrEqualTo(ProjectEntity.MAX_PROVISION_STATUS_LEN);
        assertThat(result.githubRepositoryStatus()).endsWith("...[truncated]");
        assertThat(result.linearProjectStatus().length()).isLessThanOrEqualTo(ProjectEntity.MAX_PROVISION_STATUS_LEN);
        assertThat(result.factoryReport()).contains(warning5200);

        p5200.setRepositoryUrl(result.repositoryUrl());
        p5200.setRepoUrl(result.repositoryUrl());
        p5200.setGithubRepositoryStatus(result.githubRepositoryStatus());
        p5200.setGithubRepositoryId(result.githubRepositoryId());
        p5200.setLinearProjectStatus(result.linearProjectStatus());
        p5200.setFactoryStatus(result.factoryStatus());
        p5200.setFactoryReport(result.factoryReport());

        ProjectEntity saved5200 = projectRepository.saveAndFlush(p5200);
        assertThat(saved5200.getGithubRepositoryStatus().length()).isLessThanOrEqualTo(ProjectEntity.MAX_PROVISION_STATUS_LEN);
        assertThat(saved5200.getLinearProjectStatus().length()).isLessThanOrEqualTo(ProjectEntity.MAX_PROVISION_STATUS_LEN);
        assertThat(saved5200.getRepositoryUrl()).isEqualTo("https://github.com/eneikdru/" + p5200.getSlug());
        assertThat(saved5200.getFactoryStatus()).isEqualTo("ready_local");
    }

    @Test
    @DisplayName("Barrier 15-2 (D002): createProject catch block guards against double-fault and persists provision_failed")
    void createProjectCatchBlockGuardsAgainstDoubleFault() {
        ProjectFlowService targetFlow = AopTestUtils.getTargetObject(projectFlowService);
        ProjectFactoryService originalFactory = (ProjectFactoryService) ReflectionTestUtils.getField(targetFlow, "projectFactoryService");
        ProjectFactoryService failingFactory = mock(ProjectFactoryService.class);
        try {
            ReflectionTestUtils.setField(targetFlow, "projectFactoryService", failingFactory);

            // Subcase A: provision() throws RuntimeException -> catch cleanly saves provision_failed
            when(failingFactory.provision(any(ProjectEntity.class)))
                    .thenThrow(new RuntimeException("Simulated GitHub API 502 during provisioning"));

            String nameA = "wo15-fail-" + UUID.randomUUID().toString().substring(0, 6);
            ProjectDto dtoA = projectFlowService.createProject(nameA, "greenfield", "Initial wishlist for WO15 fail test");
            assertThat(dtoA).isNotNull();
            assertThat(dtoA.factoryStatus()).isEqualTo("provision_failed");

            ProjectEntity persistedA = projectRepository.findById(dtoA.id()).orElseThrow();
            assertThat(persistedA.getFactoryStatus()).isEqualTo("provision_failed");
            assertThat(persistedA.getFactoryReport()).contains("Simulated GitHub API 502");

            // Subcase B: provision() returns dirty oversized workspacePath (>512) causing first save() to fail ->
            // catch must NOT double-fault; it reloads/sanitizes and persists factory_status='provision_failed'.
            String oversizedWorkspace = "/tmp/" + "Z".repeat(700);
            when(failingFactory.provision(any(ProjectEntity.class)))
                    .thenReturn(new ProjectFactoryResult(
                            "https://github.com/eneikdru/wo15-doublefault",
                            "created_with_webhook_warning: " + "W".repeat(5000),
                            "1476742914",
                            "skipped: Linear disabled",
                            null,
                            oversizedWorkspace,
                            "ready_with_warnings",
                            "{\"factoryStatus\":\"ready_with_warnings\"}"));

            String nameB = "wo15-dbl-" + UUID.randomUUID().toString().substring(0, 6);
            ProjectDto dtoB = projectFlowService.createProject(nameB, "greenfield", "Initial wishlist for WO15 double-fault test");
            assertThat(dtoB).isNotNull();
            assertThat(dtoB.factoryStatus()).isEqualTo("provision_failed");

            ProjectEntity persistedB = projectRepository.findById(dtoB.id()).orElseThrow();
            assertThat(persistedB.getFactoryStatus()).isEqualTo("provision_failed");
            assertThat(persistedB.getFactoryReport()).isNotBlank();

            verify(failingFactory, times(2)).provision(any(ProjectEntity.class));
        } finally {
            ReflectionTestUtils.setField(targetFlow, "projectFactoryService", originalFactory);
        }
    }

    @Test
    @DisplayName("Barrier 15-2b (D002): secondary fallback clears dirty fields if first catch save also fails")
    void persistProvisionFailureSafelyRecoversFromSecondarySaveException() {
        ProjectEntity dirty = new ProjectEntity();
        dirty.setId(UUID.randomUUID());
        dirty.setName("dirty-project");
        dirty.setSlug("dirty-project");
        dirty.setRepositoryName("dirty-project");
        dirty.setGithubRepositoryStatus("status-" + "A".repeat(1200));
        dirty.setWorkspacePath("/tmp/" + "B".repeat(700));

        ProjectRepository repoMock = mock(ProjectRepository.class);
        when(repoMock.findById(dirty.getId())).thenReturn(java.util.Optional.of(dirty));
        when(repoMock.save(dirty))
                .thenThrow(new DataIntegrityViolationException("Simulated secondary dirty field failure"))
                .thenReturn(dirty);

        ProjectFlowService targetFlow = AopTestUtils.getTargetObject(projectFlowService);
        ProjectRepository originalRepo = (ProjectRepository) ReflectionTestUtils.getField(targetFlow, "projectRepository");
        try {
            ReflectionTestUtils.setField(targetFlow, "projectRepository", repoMock);
            ProjectEntity result = ReflectionTestUtils.invokeMethod(
                    targetFlow,
                    "persistProvisionFailureSafely",
                    dirty,
                    new DataIntegrityViolationException("Primary 22001 failure"));

            assertThat(result).isNotNull();
            assertThat(result.getFactoryStatus()).isEqualTo("provision_failed");
            assertThat(result.getGithubRepositoryStatus()).isNull();
            assertThat(result.getWorkspacePath()).isNull();
            assertThat(result.getFactoryReport()).contains("Primary 22001 failure");
        } finally {
            ReflectionTestUtils.setField(targetFlow, "projectRepository", originalRepo);
        }
    }
}
