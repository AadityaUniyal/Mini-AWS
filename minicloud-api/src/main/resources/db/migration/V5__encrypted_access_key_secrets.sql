-- SigV4 verification needs each access key's raw secret, which a one-way hash cannot give
-- back. New keys store the secret AES-256-GCM encrypted with the server's master key.
-- Keys created before this migration have only the hash, so they cannot sign requests
-- and have to be replaced (IAM: create a new access key, delete the old one).
ALTER TABLE iam_access_keys ADD COLUMN secret_key_encrypted VARCHAR(512);
