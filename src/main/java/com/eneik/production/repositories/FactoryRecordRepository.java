package com.eneik.production.repositories;

import com.eneik.production.models.persistence.FactoryRecordEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface FactoryRecordRepository extends JpaRepository<FactoryRecordEntity, UUID> {
    List<FactoryRecordEntity> findByTaskIdOrderByCreatedAtDesc(UUID taskId);
    List<FactoryRecordEntity> findByTaskIdAndRecordTypeOrderByCreatedAtDesc(UUID taskId, String recordType);
    List<FactoryRecordEntity> findByProjectIdAndRecordTypeOrderByCreatedAtDesc(UUID projectId, String recordType);
    Optional<FactoryRecordEntity> findFirstByTaskIdAndRecordTypeOrderByCreatedAtDesc(UUID taskId, String recordType);
    Optional<FactoryRecordEntity> findFirstByTaskIdAndLogicalPathOrderByCreatedAtDesc(UUID taskId, String logicalPath);
}
