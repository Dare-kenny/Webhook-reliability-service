-- How the owner proved control of the target. Everyone before this used the file.
ALTER TABLE endpoints ADD COLUMN proof_method text NOT NULL DEFAULT 'FILE'
    CHECK (proof_method IN ('FILE', 'DNS', 'GITHUB'));
