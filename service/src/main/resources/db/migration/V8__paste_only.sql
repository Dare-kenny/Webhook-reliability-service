-- What to change if a result is wrong, apart from what was seen.
ALTER TABLE attack_results ADD COLUMN fix text;

-- [jooq ignore start]
-- KNOWN signs in the way of every provider on the list at once, so nobody has to choose one.
ALTER TABLE signature_settings
    DROP CONSTRAINT signature_settings_method_check,
    ADD CONSTRAINT signature_settings_method_check CHECK (method IN ('KNOWN', 'HMAC', 'TOKEN', 'NONE'));
-- [jooq ignore stop]
