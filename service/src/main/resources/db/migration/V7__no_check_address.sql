-- Developers no longer add a page that counts credits, so its settings and results have no use.
DROP TABLE check_settings;
ALTER TABLE attack_results DROP COLUMN credits_found;
