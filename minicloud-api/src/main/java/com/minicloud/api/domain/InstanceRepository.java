package com.minicloud.api.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface InstanceRepository extends JpaRepository<Instance, UUID> {
    List<Instance> findByUserId(UUID userId);
    List<Instance> findByAccountId(String accountId);
    Optional<Instance> findByIdAndAccountId(UUID id, String accountId);
    List<Instance> findByState(InstanceState state);
    List<Instance> findByAutoScalingGroupIdAndStateNot(UUID autoScalingGroupId, InstanceState state);

    /** Saves a CPU sample without touching the version, so it never conflicts with a state change. */
    @Modifying(clearAutomatically = true) @Transactional
    @Query("UPDATE Instance i SET i.cpuUsage = :cpu, i.lastHeartbeat = :at WHERE i.id = :id")
    int recordUsage(@Param("id") UUID id, @Param("cpu") double cpu, @Param("at") java.time.LocalDateTime at);
    List<Instance> findByStateNot(InstanceState state);
    List<Instance> findByAccountIdAndState(String accountId, InstanceState state);
    List<Instance> findByAccountIdAndStateNot(String accountId, InstanceState state);

    /**
     * Moves an instance to {@code to} only if it is still in {@code from}, in its own committed
     * transaction. Returns 0 when another request changed the state first.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Transactional
    @Query("UPDATE Instance i SET i.state = :to, i.version = COALESCE(i.version, 0) + 1 WHERE i.id = :id AND i.state = :from")
    int compareAndSetState(@Param("id") UUID id, @Param("from") InstanceState from, @Param("to") InstanceState to);
}
