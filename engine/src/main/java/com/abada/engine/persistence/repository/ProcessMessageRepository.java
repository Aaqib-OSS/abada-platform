package com.abada.engine.persistence.repository;

import com.abada.engine.persistence.entity.ProcessMessageEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProcessMessageRepository extends JpaRepository<ProcessMessageEntity, String> {

    /** Pending messages due for an attempt; read without a lock, each is locked when it is delivered. */
    @Query("select m.id from ProcessMessageEntity m "
            + "where m.status = com.abada.engine.persistence.entity.ProcessMessageEntity.Status.PENDING "
            + "and m.nextAttemptAt <= :now order by m.nextAttemptAt, m.id")
    List<String> findDueIds(@Param("now") Instant now, org.springframework.data.domain.Limit limit);

    /** Messages that a new wait with this key could take, oldest first. */
    @Query("select m.id from ProcessMessageEntity m where m.projectId = :projectId and m.messageName = :name "
            + "and m.correlationKey = :key "
            + "and m.status = com.abada.engine.persistence.entity.ProcessMessageEntity.Status.PENDING "
            + "order by m.createdAt, m.id")
    List<String> findWaitingIds(@Param("projectId") String projectId, @Param("name") String name,
            @Param("key") String key, org.springframework.data.domain.Limit limit);

    /** One pending message, or empty when it is settled or another replica is delivering it. */
    @Query(value = "select * from process_messages where id = :id and status = 'PENDING' for update skip locked",
            nativeQuery = true)
    Optional<ProcessMessageEntity> claim(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from ProcessMessageEntity m where m.id = :id")
    Optional<ProcessMessageEntity> findByIdForUpdate(@Param("id") String id);
}
