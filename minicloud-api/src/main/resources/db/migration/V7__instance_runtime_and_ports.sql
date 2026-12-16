-- Which runtime runs each instance (LOCAL, DOCKER, MOCK), so every later action goes to it,
-- and the port an instance listens on with the host port it is published at.
ALTER TABLE compute_instances ADD COLUMN runtime_type VARCHAR(16);
ALTER TABLE compute_instances ADD COLUMN instance_port INTEGER;
ALTER TABLE compute_instances ADD COLUMN host_port INTEGER;
