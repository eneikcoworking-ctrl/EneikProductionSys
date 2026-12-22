package com.eneik.production.repositories;

import com.eneik.production.models.persistence.FactoryBaselineSnapshotEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface FactoryBaselineSnapshotRepository extends JpaRepository<FactoryBaselineSnapshotEntity, UUID> {
    List<FactoryBaselineSnapshotEntity> findByCohortNameOrderByArchivedAtDesc(String cohortName);
    List<FactoryBaselineSnapshotEntity> findByProjectIdOrderByArchivedAtDesc(UUID projectId);
    List<FactoryBaselineSnapshotEntity> findAllByOrderByArchivedAtDesc();
}
