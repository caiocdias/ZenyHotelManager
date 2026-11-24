-- Uma divergência por intenção, tipo e pagamento (M7 E02, rodada 1 de correção da Task 3).
--
-- A verificação pela consulta repete a observação do provedor a cada rodada; a confirmação, sob a trava da intenção,
-- já não grava de novo a divergência que existe (de qualquer tipo, não só PAID_AFTER_EXPIRY). Este índice é a rede no
-- banco e substitui o parcial da V2026_11_23_1250. Não é parcial: observed_end_to_end_id é NOT NULL (todo tipo grava o
-- endToEndId observado), então nenhuma linha fica fora dele. As tabelas do payments do M7 ainda não estão em banco
-- implantado e nenhum caminho gravava a mesma observação duas vezes antes da verificação periódica desta etapa: o
-- índice aplica sobre as linhas existentes.
DROP INDEX payments.confirmation_discrepancy_paid_after_expiry_uk;

CREATE UNIQUE INDEX confirmation_discrepancy_observation_uk
    ON payments.confirmation_discrepancy (intent_id, kind, observed_end_to_end_id);
