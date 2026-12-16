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
public interface RouteRepository extends JpaRepository<Route, UUID> {
    @Query("SELECT r FROM Route r WHERE r.domainOrPath = :value")
    Optional<Route> findByDomainOrPath(@Param("value") String value);
    Optional<Route> findByUserIdAndName(UUID userId, String name);
    Optional<Route> findByAccountIdAndName(String accountId, String name);
    Optional<Route> findByIdAndAccountId(UUID id, String accountId);
    List<Route> findByUserId(UUID userId);
    List<Route> findByAccountId(String accountId);
    List<Route> findAllByEnabledTrue();
    List<Route> findByAccountIdAndEnabledTrue(String accountId);
    boolean existsByName(String name);

    /** Counts a forwarded request in the database, so concurrent requests are never lost. */
    @Modifying
    @Transactional
    @Query("UPDATE Route r SET r.requestCount = r.requestCount + 1 WHERE r.id = :id")
    void incrementRequestCount(@Param("id") UUID id);

    @Modifying
    @Transactional
    @Query("UPDATE Route r SET r.healthy = :healthy, r.lastHealthCheck = :checkedAt WHERE r.id = :id")
    void updateHealth(@Param("id") UUID id, @Param("healthy") boolean healthy, @Param("checkedAt") java.time.LocalDateTime checkedAt);
}
