-- ============================================================
--  V4__align_schema_with_entities.sql
--  Brings the Flyway schema in line with the JPA entities so the
--  application starts with spring.jpa.hibernate.ddl-auto=validate.
--  Standard SQL only: runs on both H2 and PostgreSQL.
-- ============================================================

-- Invoice.totalAmount is a double, V1 created DECIMAL(19, 4).
ALTER TABLE billing_invoices ALTER COLUMN total_amount SET DATA TYPE DOUBLE PRECISION;

-- NetworkAclRule maps rule_action and created_at, which V1 did not create.
ALTER TABLE network_acl_rules ADD COLUMN rule_action VARCHAR(10);
ALTER TABLE network_acl_rules ADD COLUMN created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP;

-- S3LambdaTrigger is owned by a user/account and stores its event names in a
-- separate collection table. V1 instead had NOT NULL columns the entity never
-- writes (bucket_id, function_id, event_type), which made every insert fail.
ALTER TABLE s3_lambda_triggers ADD COLUMN user_id VARCHAR(36);
ALTER TABLE s3_lambda_triggers ADD COLUMN account_id VARCHAR(20);
ALTER TABLE s3_lambda_triggers DROP COLUMN bucket_id;
ALTER TABLE s3_lambda_triggers DROP COLUMN function_id;
ALTER TABLE s3_lambda_triggers DROP COLUMN event_type;

CREATE TABLE IF NOT EXISTS s3_trigger_events (
    trigger_id  VARCHAR(36)  NOT NULL,
    event_name  VARCHAR(100),
    FOREIGN KEY (trigger_id) REFERENCES s3_lambda_triggers(id) ON DELETE CASCADE
);
CREATE INDEX idx_s3_trigger_events_trigger ON s3_trigger_events(trigger_id);
