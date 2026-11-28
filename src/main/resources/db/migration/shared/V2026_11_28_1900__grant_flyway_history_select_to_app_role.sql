-- O papel da aplicação lê o histórico do Flyway (M8 E14). As migrações rodam fora da api, no container de migração,
-- com o dono dos schemas; a api só confere o banco na partida (flyway.validate(), zeny.flyway.mode = validate), com o
-- próprio DataSource, e a conferência lê shared.flyway_schema_history. Só SELECT: escrever no histórico continua só
-- com o dono dos schemas.
GRANT SELECT ON TABLE shared.flyway_schema_history TO "${app_role}";
