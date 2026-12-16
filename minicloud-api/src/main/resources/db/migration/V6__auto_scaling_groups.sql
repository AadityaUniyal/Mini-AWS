-- Auto Scaling groups: a launch configuration plus min / desired / max sizes. The scaling loop
-- launches and terminates real instances to keep each group at its desired capacity, and
-- replaces instances whose process has died.
CREATE TABLE IF NOT EXISTS auto_scaling_groups (
    id                VARCHAR(36)  NOT NULL PRIMARY KEY,
    account_id        VARCHAR(20)  NOT NULL,
    user_id           VARCHAR(36)  NOT NULL,
    group_name        VARCHAR(100) NOT NULL,
    instance_type     VARCHAR(20)  NOT NULL,
    launch_command    TEXT,
    subnet_id         VARCHAR(36),
    security_group_id VARCHAR(36),
    min_size          INTEGER      NOT NULL,
    max_size          INTEGER      NOT NULL,
    desired_capacity  INTEGER      NOT NULL,
    scale_up_cpu      DOUBLE PRECISION,
    scale_down_cpu    DOUBLE PRECISION,
    created_at        TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    version           BIGINT       DEFAULT 0,
    CONSTRAINT uq_asg_account_name UNIQUE (account_id, group_name)
);

ALTER TABLE compute_instances ADD COLUMN auto_scaling_group_id VARCHAR(36);
CREATE INDEX idx_instances_asg ON compute_instances(auto_scaling_group_id);
