package com.minicloud.api.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AutoScalingGroupRepository extends JpaRepository<AutoScalingGroup, UUID> {
    List<AutoScalingGroup> findByAccountId(String accountId);
    Optional<AutoScalingGroup> findByAccountIdAndName(String accountId, String name);
    boolean existsByAccountIdAndName(String accountId, String name);
}
