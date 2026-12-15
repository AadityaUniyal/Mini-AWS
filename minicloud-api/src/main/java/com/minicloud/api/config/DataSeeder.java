package com.minicloud.api.config;

import com.minicloud.api.domain.*;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
@Order(10)
public class DataSeeder implements CommandLineRunner {

    private final UserRepository userRepository;
    private final PolicyRepository policyRepository;
    private final PasswordEncoder passwordEncoder;
    private final com.minicloud.api.route.VpcService vpcService;
    private final com.minicloud.api.auth.ServerSecrets serverSecrets;

    /** MINICLOUD_ADMIN_PASSWORD; when empty a random password is generated on first start. */
    @org.springframework.beans.factory.annotation.Value("${minicloud.admin.initial-password:}")
    private String initialAdminPassword;

    @Override
    @Transactional
    public void run(String... args) throws Exception {
        seedPolicies();
        seedUsers();
    }

    private void seedPolicies() {
        if (policyRepository.count() > 0) return;

        log.info("Seeding default IAM policies...");

        // 1. AdministratorAccess
        Policy adminPolicy = Policy.builder()
                .name("AdministratorAccess")
                .description("Provides full access to MiniCloud services and resources.")
                .managed(true)
                .document("{\"Version\": \"2012-10-17\", \"Statement\": [{\"Effect\": \"Allow\", \"Action\": \"*\", \"Resource\": \"*\"}]}")
                .build();

        // 2. S3ReadOnlyAccess
        Policy s3ReadOnly = Policy.builder()
                .name("S3ReadOnlyAccess")
                .description("Provides read-only access to MiniS3 buckets and objects.")
                .managed(true)
                .document("{\"Version\": \"2012-10-17\", \"Statement\": [{\"Effect\": \"Allow\", \"Action\": [\"s3:List*\", \"s3:Get*\"], \"Resource\": \"*\"}]}")
                .build();

        // 3. EC2FullAccess
        Policy ec2Full = Policy.builder()
                .name("EC2FullAccess")
                .description("Provides full access to MiniEC2 instances and security groups.")
                .managed(true)
                .document("{\"Version\": \"2012-10-17\", \"Statement\": [{\"Effect\": \"Allow\", \"Action\": \"ec2:*\", \"Resource\": \"*\"}]}")
                .build();

        policyRepository.saveAll(List.of(adminPolicy, s3ReadOnly, ec2Full));
    }

    private void seedUsers() {
        // Seed default admin user if no users exist
        if (userRepository.count() == 0) {
            Policy adminPolicy = policyRepository.findByName("AdministratorAccess")
                    .orElseThrow(() -> new RuntimeException("AdministratorAccess policy not found"));

            String password = initialAdminPassword;
            String passwordSource = "MINICLOUD_ADMIN_PASSWORD";
            if (password == null || password.isBlank()) {
                // No built-in default: generate one and leave it in a file only the server user can read.
                password = com.minicloud.api.auth.ServerSecrets.randomPassword(12);
                // A file left from an earlier database is stale (that database is gone), so replace it.
                passwordSource = serverSecrets.writePrivateFile("initial-admin-password.txt", password + System.lineSeparator()).toString();
            }

            User admin = User.builder()
                    .username("admin")
                    .email("admin@minicloud.io")
                    .accountId("123456789012")
                    .passwordHash(passwordEncoder.encode(password))
                    .role(UserRole.ADMIN)
                    .rootUser(true)
                    .enabled(true)
                    .policies(Set.of(adminPolicy))
                    .build();

            userRepository.save(admin);

            // Provision default networking for the admin account
            vpcService.createDefaultVpc("123456789012");

            log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
            log.info("  MiniCloud initialized — default admin created");
            log.info("  Account ID: 123456789012");
            log.info("  Email     : admin@minicloud.io");
            log.info("  Username  : admin");
            log.info("  Password  : in {}", passwordSource);
            log.info("  UI       : Java Swing Desktop Panel (auto-opened)");
            log.info("  Health   : http://localhost:8080/actuator/health");
            log.info("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━");
        } else {
            log.info("MiniCloud API started — {} users in system", userRepository.count());
        }
    }
}
