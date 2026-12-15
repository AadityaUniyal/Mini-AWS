package com.minicloud.api.domain;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Entity
@Table(name = "storage_objects")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class StorageObject {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false)
    private UUID bucketId;

    @Column(nullable = false, length = 500)
    private String objectKey;

    private String contentType;
    private long sizeBytes;
    private String etag;
    private String localPath;

    // Binary column, not @Lob: the migrations declare BYTEA, which is bytea on PostgreSQL and
    // BINARY VARYING on H2. @Lob would expect BLOB on H2 but an oid large object on PostgreSQL.
    // Length matches spring.servlet.multipart.max-file-size (100MB).
    @JdbcTypeCode(SqlTypes.VARBINARY)
    @Column(length = 100 * 1024 * 1024)
    private byte[] content; // Fallback / small objects

    @Builder.Default
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "storage_object_metadata", joinColumns = @JoinColumn(name = "object_id"))
    @MapKeyColumn(name = "meta_key")
    @Column(name = "meta_value")
    private Map<String, String> metadata = new HashMap<>();

    private LocalDateTime lastModified;

    @Version
    private Long version;

    @CreatedDate
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
