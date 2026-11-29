-- Só de teste (MigrationMainTest e FlywayModeTest, M8 E14): migração aditiva de uma versão mais nova, aplicada antes
-- de uma versão anterior da aplicação ou do ponto de entrada (rollback de versão), que não a conhece.
CREATE TABLE shared.future_probe (id uuid PRIMARY KEY);
