package com.minicloud.api.rds;

import com.minicloud.api.audit.AuditService;
import com.minicloud.api.auth.SecurityUtils;
import com.minicloud.api.domain.RdsInstance;
import com.minicloud.api.domain.RdsRepository;
import com.minicloud.api.domain.User;
import com.minicloud.api.domain.UserRepository;
import com.minicloud.api.dto.RdsResponse;
import com.minicloud.api.exception.ResourceNotFoundException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.h2.tools.Server;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * MiniRDS: each database instance is an H2 database served over TCP by its own H2 server on
 * its own port.
 *
 * <p>How access is controlled:
 * <ul>
 *   <li>The database is created up front with the master user's name and password, so the
 *       database itself checks them; there is no {@code sa} user with an empty password.</li>
 *   <li>The H2 server runs without {@code -tcpAllowOthers}, so it accepts connections from this
 *       machine only, and without {@code -ifNotExists}, so a client cannot create new databases
 *       on it (H2 treats remote database creation as a way to run code on the host).</li>
 *   <li>Each instance has its own directory, so one instance's port cannot open another
 *       instance's files.</li>
 *   <li>MiniCloud keeps only a BCrypt hash of the master password.</li>
 * </ul>
 */
@Slf4j
@Service
public class RdsService {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,62}");
    private static final int MIN_PASSWORD_LENGTH = 8;
    private static final BCryptPasswordEncoder PASSWORD_HASHER = new BCryptPasswordEncoder();

    private final RdsRepository rdsRepository;
    private final AuditService auditService;
    private final UserRepository userRepository;
    private final Path dataRoot;

    private final Map<UUID, Server> activeH2Servers = new ConcurrentHashMap<>();
    /** Picking a port and saving the row that claims it happen under this lock. */
    private final Object portLock = new Object();

    public RdsService(RdsRepository rdsRepository, AuditService auditService, UserRepository userRepository,
                      @Value("${minicloud.rds.data-dir:minicloud-data/rds}") String dataDir) {
        this.rdsRepository = rdsRepository;
        this.auditService = auditService;
        this.userRepository = userRepository;
        this.dataRoot = Path.of(dataDir).toAbsolutePath().normalize();
    }

    public List<RdsResponse> listInstancesForAccount(String accountId) {
        return rdsRepository.findByAccountId(accountId).stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /** Instances {@code userId} created, if they are in {@code accountId}. */
    public List<RdsResponse> listInstancesForUser(String accountId, UUID userId) {
        return rdsRepository.findByUserId(userId).stream()
                .filter(db -> accountId.equals(db.getAccountId()))
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * Creates the database and starts serving it; returns once it is RUNNING (or throws, leaving
     * the instance FAILED). Called from a background task, so the caller is passed in.
     */
    public RdsResponse launchInstance(UUID userId, String accountId, String name, String dbName,
                                      String masterUsername, String masterPassword, UUID securityGroupId) {
        String database = dbName == null || dbName.isBlank() ? "minidb" : dbName.trim();
        String user = masterUsername == null || masterUsername.isBlank() ? "admin" : masterUsername.trim();
        requireIdentifier("databaseName", database);
        requireIdentifier("masterUsername", user);
        if (masterPassword == null || masterPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("masterPassword must be at least " + MIN_PASSWORD_LENGTH + " characters");
        }

        RdsInstance saved;
        synchronized (portLock) {
            if (rdsRepository.findByName(name).isPresent()) {
                throw new IllegalStateException("RDS instance with name '" + name + "' already exists.");
            }
            saved = rdsRepository.save(RdsInstance.builder()
                    .userId(userId)
                    .accountId(accountId)
                    .name(name)
                    .dbName(database)
                    .masterUsername(user)
                    .masterPassword(PASSWORD_HASHER.encode(masterPassword))
                    .port(findAvailablePort())
                    .securityGroupId(securityGroupId)
                    .status("PENDING")
                    .createdAt(LocalDateTime.now())
                    .build());
        }

        try {
            createDatabase(saved, masterPassword);
            startH2Server(saved);
            saved.setStatus("RUNNING");
            saved.setEndpoint("localhost:" + saved.getPort());
            saved = rdsRepository.save(saved);
        } catch (Exception e) {
            log.error("Failed to launch RDS instance {}: {}", saved.getId(), e.getMessage());
            saved.setStatus("FAILED");
            rdsRepository.save(saved);
            throw new IllegalStateException("RDS instance " + name + " failed to start: " + e.getMessage(), e);
        }
        auditService.recordSuccess(usernameOf(userId), "RDS", "CreateDBInstance", saved.getName());
        return toResponse(saved);
    }

    public RdsResponse stopInstance(UUID id) {
        RdsInstance instance = ownedInstance(id);
        if (!"RUNNING".equals(instance.getStatus())) {
            throw new IllegalStateException("RDS instance is not running (status " + instance.getStatus() + ")");
        }
        stopH2Server(instance.getId());
        instance.setStatus("STOPPED");
        RdsInstance saved = rdsRepository.save(instance);
        auditService.recordSuccess(SecurityUtils.getAuthenticatedUsername(), "RDS", "StopDBInstance", saved.getName());
        return toResponse(saved);
    }

    public RdsResponse startInstance(UUID id) {
        RdsInstance instance = ownedInstance(id);
        if (!"STOPPED".equals(instance.getStatus()) && !"FAILED".equals(instance.getStatus())) {
            throw new IllegalStateException("RDS instance must be STOPPED or FAILED to start (status " + instance.getStatus() + ")");
        }
        try {
            if (!Files.exists(instanceDir(instance).resolve(instance.getDbName() + ".mv.db"))) {
                throw new IOException("the database files are missing from " + instanceDir(instance));
            }
            startH2Server(instance);
            instance.setStatus("RUNNING");
        } catch (Exception e) {
            log.error("Failed to start RDS instance {}: {}", instance.getId(), e.getMessage());
            instance.setStatus("FAILED");
            rdsRepository.save(instance);
            throw new IllegalStateException("RDS instance " + instance.getName() + " failed to start: " + e.getMessage(), e);
        }
        RdsInstance saved = rdsRepository.save(instance);
        auditService.recordSuccess(SecurityUtils.getAuthenticatedUsername(), "RDS", "StartDBInstance", saved.getName());
        return toResponse(saved);
    }

    /** Stops the server, deletes the database files and forgets the instance, like DeleteDBInstance. */
    public void terminateInstance(UUID id) {
        RdsInstance instance = ownedInstance(id);
        stopH2Server(instance.getId());
        deleteRecursively(instanceDir(instance));
        rdsRepository.delete(instance);
        auditService.recordSuccess(SecurityUtils.getAuthenticatedUsername(), "RDS", "DeleteDBInstance", instance.getName());
    }

    private RdsInstance ownedInstance(UUID id) {
        RdsInstance instance = rdsRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("RDS instance not found: " + id));
        SecurityUtils.validateAccountOwnership(instance.getAccountId());
        return instance;
    }

    /** Opening an H2 file database that does not exist creates it, with this user as its admin. */
    private void createDatabase(RdsInstance inst, String password) throws Exception {
        Path dir = instanceDir(inst);
        Files.createDirectories(dir);
        String url = "jdbc:h2:file:" + dir.resolve(inst.getDbName()).toString().replace('\\', '/');
        try (Connection ignored = DriverManager.getConnection(url, inst.getMasterUsername(), password)) {
            log.info("Created database {} for RDS instance [{}]", inst.getDbName(), inst.getName());
        }
    }

    private void startH2Server(RdsInstance inst) throws Exception {
        Server server = Server.createTcpServer(
                "-tcpPort", String.valueOf(inst.getPort()),
                "-baseDir", instanceDir(inst).toString()
        ).start();
        activeH2Servers.put(inst.getId(), server);
        log.info("RDS instance [{}] serving on localhost:{}", inst.getName(), inst.getPort());
    }

    private void stopH2Server(UUID id) {
        Server server = activeH2Servers.remove(id);
        if (server != null && server.isRunning(false)) {
            server.stop();
            log.info("Stopped RDS instance [{}]", id);
        }
    }

    private Path instanceDir(RdsInstance inst) {
        String account = inst.getAccountId() != null ? inst.getAccountId() : "no-account";
        return dataRoot.resolve(account).resolve(inst.getId().toString());
    }

    /** Called with {@link #portLock} held, so two launches cannot pick the same free port. */
    private int findAvailablePort() {
        for (int port = 9000; port < 9200; port++) {
            if (rdsRepository.findByPort(port).isEmpty()) {
                try (ServerSocket socket = new ServerSocket(port)) {
                    return port;
                } catch (IOException inUseElsewhere) {
                    // another program has it: try the next one
                }
            }
        }
        throw new IllegalStateException("No free port between 9000 and 9199 for a new RDS instance");
    }

    private static void requireIdentifier(String field, String value) {
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must start with a letter and contain only letters, digits and _ (max 63)");
        }
    }

    private String usernameOf(UUID userId) {
        return userId == null ? "system" : userRepository.findById(userId).map(User::getUsername).orElse(userId.toString());
    }

    private static void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    log.warn("Could not delete {}: {}", path, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("Could not delete {}: {}", dir, e.getMessage());
        }
    }

    private RdsResponse toResponse(RdsInstance inst) {
        return RdsResponse.builder()
                .id(inst.getId().toString())
                .name(inst.getName())
                .status(inst.getStatus())
                .port(inst.getPort())
                .endpoint("localhost:" + inst.getPort())
                .databaseName(inst.getDbName())
                .masterUsername(inst.getMasterUsername())
                .securityGroupId(inst.getSecurityGroupId() != null ? inst.getSecurityGroupId().toString() : null)
                .createdAt(inst.getCreatedAt() != null ? inst.getCreatedAt().format(FMT) : "")
                .build();
    }

    @PreDestroy
    public void cleanup() {
        log.info("Stopping {} RDS instance server(s)", activeH2Servers.size());
        activeH2Servers.values().forEach(server -> {
            if (server.isRunning(false)) {
                server.stop();
            }
        });
        activeH2Servers.clear();
    }
}
