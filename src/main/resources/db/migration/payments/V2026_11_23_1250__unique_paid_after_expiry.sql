-- Uma divergência PAID_AFTER_EXPIRY por intenção e pagamento (M7 E02, rodada 1 de correção da Task 2).
--
-- Dois avisos do webhook (ou o aviso e o job) podem verificar ao mesmo tempo a mesma cobrança vencida e paga. A
-- confirmação, sob a trava da intenção, já não grava de novo a divergência que existe; este índice é a rede no banco.
-- Vale só para PAID_AFTER_EXPIRY: os demais tipos seguem como antes. A tabela é append-only (nada é apagado), e até
-- esta etapa nenhum caminho gravava essa divergência duas vezes para o mesmo pagamento, por isso o índice aplica sobre
-- as linhas existentes.
CREATE UNIQUE INDEX confirmation_discrepancy_paid_after_expiry_uk
    ON payments.confirmation_discrepancy (intent_id, observed_end_to_end_id)
    WHERE kind = 'PAID_AFTER_EXPIRY';
