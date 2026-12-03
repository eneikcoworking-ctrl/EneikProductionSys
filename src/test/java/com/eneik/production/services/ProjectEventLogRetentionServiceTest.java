package com.eneik.production.services;

import com.eneik.production.models.persistence.ProjectEntity;
import com.eneik.production.models.persistence.ProjectEventLogEntity;
import com.eneik.production.models.persistence.ProjectStatus;
import com.eneik.production.repositories.ProjectEventLogRepository;
import com.eneik.production.repositories.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * This policy deletes data, so its mistakes are unrecoverable - a log wrongly dropped cannot be
 * reconstructed. These tests pin the boundaries that matter rather than the mechanics: what must survive
 * is more important here than what gets removed.
 */
class ProjectEventLogRetentionServiceTest {

    private ProjectEventLogRepository repository;
    private ProjectRepository projectRepository;
    private ProjectEventLogRetentionService service;

    @BeforeEach
    void setUp() {
        repository = mock(ProjectEventLogRepository.class);
        projectRepository = mock(ProjectRepository.class);
        service = new ProjectEventLogRetentionService(repository, projectRepository, null);
        ReflectionTestUtils.setField(service, "self", service);
        ReflectionTestUtils.setField(service, "retainAfterAcceptedDays", 30);
        ReflectionTestUtils.setField(service, "maxEntriesPerProject", 20000);
    }

    private ProjectEntity project(ProjectStatus status, Instant acceptedAt) {
        ProjectEntity p = new ProjectEntity();
        p.setId(UUID.randomUUID());
        p.setStatus(status);
        p.setAcceptedAt(acceptedAt);
        return p;
    }

    @Test
    void neverTouchesTheLogOfAProjectThatIsStillRunning() {
        ProjectEntity active = project(ProjectStatus.active, null);
        when(projectRepository.findAll()).thenReturn(List.of(active));
        when(repository.countByProjectId(active.getId())).thenReturn(500L);

        service.enforceRetention();

        verify(repository, never()).deleteByProjectIdAndCreatedAtBefore(any(), any());
    }

    /**
     * The operator's requirement was a full log "from project start to its acceptance". Age alone must
     * therefore never trigger deletion - an old entry on an unaccepted project is exactly what that
     * sentence asks to keep.
     */
    @Test
    void keepsOldEntriesWhileTheProjectHasNotBeenAccepted() {
        ProjectEntity waiting = project(ProjectStatus.waiting, null);
        when(projectRepository.findAll()).thenReturn(List.of(waiting));
        when(repository.countByProjectId(waiting.getId())).thenReturn(19_999L);

        service.enforceRetention();

        verify(repository, never()).deleteByProjectIdAndCreatedAtBefore(any(), any());
    }

    @Test
    void keepsAFrozenProjectsLogBecauseFrozenIsPausedNotFinished() {
        ProjectEntity frozen = project(ProjectStatus.frozen, null);
        when(projectRepository.findAll()).thenReturn(List.of(frozen));
        when(repository.countByProjectId(frozen.getId())).thenReturn(100L);

        service.enforceRetention();

        verify(repository, never()).deleteByProjectIdAndCreatedAtBefore(any(), any());
    }

    @Test
    void keepsAnAcceptedProjectsLogThroughTheGracePeriod() {
        ProjectEntity justAccepted = project(ProjectStatus.accepted, Instant.now().minus(3, ChronoUnit.DAYS));
        when(projectRepository.findAll()).thenReturn(List.of(justAccepted));
        when(repository.countByProjectId(justAccepted.getId())).thenReturn(100L);

        service.enforceRetention();

        verify(repository, never()).deleteByProjectIdAndCreatedAtBefore(any(), any());
    }

    @Test
    void dropsAnAcceptedProjectsLogOnceTheGracePeriodHasPassed() {
        ProjectEntity longAccepted = project(ProjectStatus.accepted, Instant.now().minus(90, ChronoUnit.DAYS));
        when(projectRepository.findAll()).thenReturn(List.of(longAccepted));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(longAccepted.getId()), any())).thenReturn(42);

        service.enforceRetention();

        verify(repository).deleteByProjectIdAndCreatedAtBefore(eq(longAccepted.getId()), any());
    }

    /**
     * The ceiling is the bound that stops one unaccepted project filling the database on its own. It must
     * keep the NEWEST entries: recent history is what anyone diagnosing a stalled project reads.
     */
    @Test
    void trimsOnlyTheExcessAndKeepsTheNewestEntries() {
        UUID projectId = UUID.randomUUID();
        Instant cutoff = Instant.now().minus(10, ChronoUnit.DAYS);
        ProjectEventLogEntity oldestKeptBoundary = new ProjectEventLogEntity();
        oldestKeptBoundary.setCreatedAt(cutoff);

        when(repository.countByProjectId(projectId)).thenReturn(20_005L);
        when(repository.findByProjectIdOrderByCreatedAtAsc(eq(projectId), any(Pageable.class)))
                .thenReturn(List.of(oldestKeptBoundary));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(projectId), eq(cutoff))).thenReturn(5);

        int removed = service.trimToCeiling(projectId, 20_000);

        org.assertj.core.api.Assertions.assertThat(removed).isEqualTo(5);
        verify(repository).deleteByProjectIdAndCreatedAtBefore(eq(projectId), eq(cutoff));
    }

    @Test
    void oneProjectFailingDoesNotStopTheSweep() {
        ProjectEntity broken = project(ProjectStatus.accepted, Instant.now().minus(90, ChronoUnit.DAYS));
        ProjectEntity healthy = project(ProjectStatus.accepted, Instant.now().minus(90, ChronoUnit.DAYS));
        when(projectRepository.findAll()).thenReturn(List.of(broken, healthy));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(broken.getId()), any()))
                .thenThrow(new RuntimeException("simulated DB failure"));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(healthy.getId()), any())).thenReturn(7);

        service.enforceRetention();

        verify(repository).deleteByProjectIdAndCreatedAtBefore(eq(healthy.getId()), any());
    }

    @Test
    void trimToCeilingRequestsSingleRowPageAndBoundsBatchOffsetWithLargeExcess() {
        UUID projectId = UUID.randomUUID();
        Instant cutoff = Instant.now().minus(5, ChronoUnit.DAYS);
        ProjectEventLogEntity boundary = new ProjectEventLogEntity();
        boundary.setCreatedAt(cutoff);

        // Simulated large excess matching live measurement: 56,382 total rows, ceiling 20,000 -> excess = 36,382
        when(repository.countByProjectId(projectId)).thenReturn(56_382L);
        when(repository.findByProjectIdOrderByCreatedAtAsc(eq(projectId), any(Pageable.class)))
                .thenReturn(List.of(boundary));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(projectId), eq(cutoff))).thenReturn(500);

        int removed = service.trimToCeiling(projectId, 20_000);

        // 20 batches * 500 rows/batch = 10,000 rows bounded per cycle (never one 36k-row lock)
        org.assertj.core.api.Assertions.assertThat(removed).isEqualTo(10_000);
        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository, times(20)).findByProjectIdOrderByCreatedAtAsc(eq(projectId), pageableCaptor.capture());
        verify(repository, times(20)).deleteByProjectIdAndCreatedAtBefore(eq(projectId), eq(cutoff));

        // ELVIN_GOLDMAN_01_RELIABILITY_CHAIN / D010 + D013: Page size is 1 and offset is bounded by batch size (499)
        for (Pageable pageable : pageableCaptor.getAllValues()) {
            org.assertj.core.api.Assertions.assertThat(pageable.getPageSize()).isEqualTo(1);
            org.assertj.core.api.Assertions.assertThat(pageable.getPageNumber()).isEqualTo(499);
        }
    }

    @Test
    void trimToCeilingDoesNotHoldOuterTransactionalAnnotation() throws Exception {
        Method trimMethod = ProjectEventLogRetentionService.class.getDeclaredMethod("trimToCeiling", UUID.class, int.class);
        Method enforceMethod = ProjectEventLogRetentionService.class.getDeclaredMethod("enforceRetention");
        Method deleteBeforeMethod = ProjectEventLogRetentionService.class.getDeclaredMethod("deleteBefore", UUID.class, Instant.class);

        // D013 falsification guard: count + boundary lookup must NOT share an outer @Transactional with batch deletes
        org.assertj.core.api.Assertions.assertThat(trimMethod.isAnnotationPresent(Transactional.class)).isFalse();
        org.assertj.core.api.Assertions.assertThat(enforceMethod.isAnnotationPresent(Transactional.class)).isFalse();
        org.assertj.core.api.Assertions.assertThat(deleteBeforeMethod.isAnnotationPresent(Transactional.class)).isTrue();
    }

    @Test
    void trimToCeilingDelegatesEachBatchToSelfProxyAndStopsWhenZeroDeleted() {
        UUID projectId = UUID.randomUUID();
        Instant cutoff = Instant.now().minus(1, ChronoUnit.DAYS);
        ProjectEventLogEntity boundary = new ProjectEventLogEntity();
        boundary.setCreatedAt(cutoff);

        ProjectEventLogRetentionService selfProxy = mock(ProjectEventLogRetentionService.class);
        ReflectionTestUtils.setField(service, "self", selfProxy);

        when(repository.countByProjectId(projectId)).thenReturn(21_200L);
        when(repository.findByProjectIdOrderByCreatedAtAsc(eq(projectId), any(Pageable.class)))
                .thenReturn(List.of(boundary));
        when(selfProxy.deleteBefore(projectId, cutoff)).thenReturn(500, 0);

        int removed = service.trimToCeiling(projectId, 20_000);

        org.assertj.core.api.Assertions.assertThat(removed).isEqualTo(500);
        verify(selfProxy, times(2)).deleteBefore(projectId, cutoff);
        verify(repository, atLeastOnce()).findByProjectIdOrderByCreatedAtAsc(eq(projectId), any(Pageable.class));
    }

    @Test
    void retentionIsConfiguredWithFrequentFixedDelayNotDailyCron() throws Exception {
        Method method = ProjectEventLogRetentionService.class.getDeclaredMethod("enforceRetention");
        Scheduled scheduled = method.getAnnotation(Scheduled.class);

        // ALONZO_CHERCH_21_DERIVED_CUTOFF / D010: Frequency derived from growth rate (~2500/hr)
        // Must use frequent fixed-delay, not a once-a-day cron that lets rows double
        org.assertj.core.api.Assertions.assertThat(scheduled).isNotNull();
        org.assertj.core.api.Assertions.assertThat(scheduled.fixedDelayString())
                .contains("project-event-log.retention-fixed-delay-ms");
        org.assertj.core.api.Assertions.assertThat(scheduled.cron()).isEmpty();
    }

    @Test
    void enforceRetentionTrimsExcessInSingleCycleWhenCountExceedsCeiling() {
        ProjectEntity active = project(ProjectStatus.active, null);
        Instant cutoff = Instant.now().minus(2, ChronoUnit.HOURS);
        ProjectEventLogEntity boundary = new ProjectEventLogEntity();
        boundary.setCreatedAt(cutoff);

        when(projectRepository.findAll()).thenReturn(List.of(active));
        when(repository.countByProjectId(active.getId())).thenReturn(20_042L);
        when(repository.findByProjectIdOrderByCreatedAtAsc(eq(active.getId()), any(Pageable.class)))
                .thenReturn(List.of(boundary));
        when(repository.deleteByProjectIdAndCreatedAtBefore(eq(active.getId()), eq(cutoff))).thenReturn(42);

        service.enforceRetention();

        verify(repository).deleteByProjectIdAndCreatedAtBefore(eq(active.getId()), eq(cutoff));
        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findByProjectIdOrderByCreatedAtAsc(eq(active.getId()), captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getPageSize()).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(captor.getValue().getPageNumber()).isEqualTo(41);
    }
}
