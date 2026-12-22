package com.eneik.production.kaizen.repository;

import com.eneik.production.kaizen.model.KaizenPolicyAdjustmentEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface KaizenPolicyAdjustmentRepository extends JpaRepository<KaizenPolicyAdjustmentEntity, UUID> {
    Optional<KaizenPolicyAdjustmentEntity> findFirstByProposalIdOrderByAppliedAtDesc(String proposalId);
    List<KaizenPolicyAdjustmentEntity> findByStatusOrderByAppliedAtDesc(String status);
    List<KaizenPolicyAdjustmentEntity> findByProjectIdAndStatusOrderByAppliedAtDesc(UUID projectId, String status);
    Optional<KaizenPolicyAdjustmentEntity> findFirstByRuleKeyAndStatusInOrderByAppliedAtDesc(String ruleKey, List<String> statuses);
    Optional<KaizenPolicyAdjustmentEntity> findFirstByProjectIdAndRuleKeyAndStatusInOrderByAppliedAtDesc(
            UUID projectId, String ruleKey, List<String> statuses);
}
