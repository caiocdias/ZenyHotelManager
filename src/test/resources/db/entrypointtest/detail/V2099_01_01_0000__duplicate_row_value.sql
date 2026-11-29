-- Falha de propósito com um valor de linha que não aparece no texto de nenhum comando (MigrationEntryPointAttackTest):
-- o DETAIL do PostgreSQL ("Key (v)=(...) already exists") é o único lugar de onde ele poderia chegar ao log.
CREATE TABLE shared.entrypoint_detail_probe (v text UNIQUE);
INSERT INTO shared.entrypoint_detail_probe VALUES ('dado' || '-pessoal-' || 'sigiloso');
INSERT INTO shared.entrypoint_detail_probe SELECT v FROM shared.entrypoint_detail_probe;
