package com.eneik.production.kaizen.repository;

import com.eneik.production.kaizen.model.KaizenExperienceCapsuleEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface KaizenExperienceCapsuleRepository extends JpaRepository<KaizenExperienceCapsuleEntity, UUID> {

    Optional<KaizenExperienceCapsuleEntity> findFirstBySourceTaskId(UUID sourceTaskId);

    List<KaizenExperienceCapsuleEntity> findByStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(
            Collection<String> statuses);

    List<KaizenExperienceCapsuleEntity> findByStackTagAndStatusInOrderByUtilityScoreDescCausalWitnessCountDescCreatedAtDesc(
            String stackTag, Collection<String> statuses);

    List<KaizenExperienceCapsuleEntity> findByProjectIdAndStatusOrderByCreatedAtDesc(
            UUID projectId, String status);

    List<KaizenExperienceCapsuleEntity> findByStatusOrderByCreatedAtDesc(String status);

    List<KaizenExperienceCapsuleEntity> findByProjectIdOrderByUtilityScoreDescCreatedAtDesc(UUID projectId);

    List<KaizenExperienceCapsuleEntity> findAllByOrderByUtilityScoreDescCreatedAtDesc();
}
