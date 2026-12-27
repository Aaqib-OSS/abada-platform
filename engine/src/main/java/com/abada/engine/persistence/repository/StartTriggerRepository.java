package com.abada.engine.persistence.repository;

import com.abada.engine.persistence.entity.StartTriggerEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StartTriggerRepository extends JpaRepository<StartTriggerEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from StartTriggerEntity t where t.projectId = :projectId and t.processKey = :processKey "
            + "order by t.position")
    List<StartTriggerEntity> findOfProcessForUpdate(@Param("projectId") String projectId,
            @Param("processKey") String processKey);

    List<StartTriggerEntity> findByProjectIdOrderByProcessKeyAscPositionAsc(String projectId);

    /** The next due schedule of an active project; one another replica is firing right now is skipped. */
    @Query(value = "select * from process_start_triggers where trigger_type = 'TIMER' and paused = false "
            + "and next_fire_at <= :now and project_id in (select id from projects where status = 'ACTIVE') "
            + "order by next_fire_at, id limit 1 for update skip locked", nativeQuery = true)
    Optional<StartTriggerEntity> claimDue(@Param("now") Instant now);

    /** The processes of an active project a message with this name starts. */
    @Query("select t from StartTriggerEntity t where t.projectId = :projectId "
            + "and t.type = com.abada.engine.persistence.entity.StartTriggerEntity.Type.MESSAGE "
            + "and t.messageName = :messageName and t.paused = false "
            + "and exists (select p.id from ProjectEntity p where p.id = t.projectId "
            + "and p.status = com.abada.engine.persistence.entity.ProjectEntity.Status.ACTIVE) "
            + "order by t.processKey")
    List<StartTriggerEntity> findStartedBy(@Param("projectId") String projectId,
            @Param("messageName") String messageName);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from StartTriggerEntity t where t.id = :id and t.projectId = :projectId")
    Optional<StartTriggerEntity> findForUpdate(@Param("projectId") String projectId, @Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from StartTriggerEntity t where t.id = :id")
    Optional<StartTriggerEntity> findByIdForUpdate(@Param("id") String id);
}
