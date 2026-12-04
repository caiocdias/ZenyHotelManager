-- E39 do M7: duas situações que passavam sem rastro viram divergência de confirmação.
--
-- FAILED_AFTER_SUCCESS: o provedor diz recusada ou removida uma intenção já confirmada. Leva o valor e o endToEndId da
-- intenção (nulo no cartão), sem transação nem devolução; uma por intenção (o índice parcial abaixo, porque o
-- endToEndId nulo não deduplica no índice da observação).
-- CARD_APPROVED_AFTER_DECLINE: o terminal TEF reportou aprovado o par terminal + NSU já gravado como recusa na mesma
-- intenção. Leva a transação recusada (card_transaction_id, como CARD_APPROVED_AFTER_FINAL) e o valor reportado, sem
-- endToEndId; uma por transação (o índice confirmation_discrepancy_card_uk já existente).
--
-- Só troca CHECK e acrescenta um índice: nenhuma coluna nem linha muda; todas as linhas existentes têm um tipo antigo e
-- valem nos CHECK novos. A api anterior lê o kind como texto na lista da E31 e só converte os tipos que seguram a
-- intenção (AMOUNT_MISMATCH, DUPLICATE_END_TO_END_ID), então segue subindo e lendo com os tipos novos gravados.
ALTER TABLE payments.confirmation_discrepancy
    DROP CONSTRAINT confirmation_discrepancy_kind_ck,
    ADD CONSTRAINT confirmation_discrepancy_kind_ck CHECK (kind IN
        ('AMOUNT_MISMATCH', 'PAID_AFTER_EXPIRY', 'PAID_AFTER_FAILURE', 'DIFFERENT_END_TO_END_ID',
         'DUPLICATE_END_TO_END_ID', 'REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS', 'CARD_APPROVED_AFTER_FINAL',
         'FAILED_AFTER_SUCCESS', 'CARD_APPROVED_AFTER_DECLINE')),
    DROP CONSTRAINT confirmation_discrepancy_card_ck,
    ADD CONSTRAINT confirmation_discrepancy_card_ck CHECK (
        (kind IN ('CARD_APPROVED_AFTER_FINAL', 'CARD_APPROVED_AFTER_DECLINE')) = (card_transaction_id IS NOT NULL)),
    DROP CONSTRAINT confirmation_discrepancy_end_to_end_required_ck,
    ADD CONSTRAINT confirmation_discrepancy_end_to_end_required_ck CHECK (
        kind IN ('CARD_APPROVED_AFTER_FINAL', 'REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS',
                 'FAILED_AFTER_SUCCESS', 'CARD_APPROVED_AFTER_DECLINE')
            OR observed_end_to_end_id IS NOT NULL);

CREATE UNIQUE INDEX confirmation_discrepancy_failed_after_success_uk
    ON payments.confirmation_discrepancy (intent_id)
    WHERE kind = 'FAILED_AFTER_SUCCESS';
