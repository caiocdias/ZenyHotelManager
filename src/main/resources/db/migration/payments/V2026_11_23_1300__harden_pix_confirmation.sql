-- Confirmação endurecida (M7 E02, D8 do plano; ARCHITECTURE §12.2).
--
-- Um pagamento Pix (o endToEndId) prova uma intenção só. A confirmação já procura o mesmo endToEndId em outra intenção
-- e grava a divergência DUPLICATE_END_TO_END_ID em vez de confirmar; o índice único parcial é a rede no banco contra a
-- corrida entre duas intenções confirmadas ao mesmo tempo com o mesmo pagamento (a segunda falha e a verificação
-- seguinte grava a divergência). Até esta etapa só a confirmação posterior (E01) grava o endToEndId, uma vez por
-- intenção, e nenhum caminho o repetia em outra intenção: o índice aplica sobre as linhas existentes.
ALTER TABLE payments.confirmation_discrepancy
    DROP CONSTRAINT confirmation_discrepancy_kind_ck,
    ADD CONSTRAINT confirmation_discrepancy_kind_ck CHECK (kind IN
        ('AMOUNT_MISMATCH', 'PAID_AFTER_EXPIRY', 'PAID_AFTER_FAILURE', 'DIFFERENT_END_TO_END_ID',
         'DUPLICATE_END_TO_END_ID'));

CREATE UNIQUE INDEX payment_intent_end_to_end_id_uk ON payments.payment_intent (end_to_end_id)
    WHERE end_to_end_id IS NOT NULL;
