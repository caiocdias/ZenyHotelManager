-- Resolução das intenções seguras já finais (M7 E40; RN-03, RNF-10; ARCHITECTURE §12.2 "Intenção segura depois de
-- final (M7 E40)").
--
-- Só uma tabela nova (aditiva): a `api` anterior sobe com ela aplicada e não a lê (volta a mostrar `held`). *Append-only*:
--
--   payments.held_intent_settlement  a decisão sobre uma intenção `SUCCEEDED`, `EXPIRED` ou `FAILED` que segue segura
--                                    (o Pix encerrado pela E29 com dinheiro sem dono, o Smart POS segurado depois de
--                                    final) e o caminho do dinheiro: nada a devolver (`CLEARED`) ou devolvido fora do
--                                    servidor (`RETURNED_OUTSIDE`); uma por intenção.
--
-- A intenção não muda (já é final) nem as marcas de "segura"; o `held` derivado cai com esta linha.
-- reconciliation_item_id: no Pix, o item do dinheiro sem dono que a resolução da E29 guardou; senão nulo. Sem texto livre
-- do provedor nem número de cartão: só ids e o motivo do operador (a guarda de número de cartão é da aplicação).
CREATE TABLE payments.held_intent_settlement
(
    id                     UUID                     NOT NULL,
    intent_id              UUID                     NOT NULL,
    outcome                VARCHAR(20)              NOT NULL,
    hold_reason            VARCHAR(30)              NOT NULL,
    intent_status          VARCHAR(10)              NOT NULL,
    reconciliation_item_id UUID,
    reason                 VARCHAR(500)             NOT NULL,
    resolved_by            UUID                     NOT NULL,
    approved_by            UUID,
    resolved_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT held_intent_settlement_pk PRIMARY KEY (id),
    CONSTRAINT held_intent_settlement_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT held_intent_settlement_item_fk FOREIGN KEY (reconciliation_item_id)
        REFERENCES payments.reconciliation_item (id),
    -- Uma resolução por intenção: a corrida perde neste índice.
    CONSTRAINT held_intent_settlement_intent_uk UNIQUE (intent_id),
    CONSTRAINT held_intent_settlement_outcome_ck CHECK (outcome IN ('CLEARED', 'RETURNED_OUTSIDE')),
    CONSTRAINT held_intent_settlement_hold_reason_ck CHECK (hold_reason IN ('AMOUNT_MISMATCH',
        'DUPLICATE_END_TO_END_ID', 'MISMATCH', 'UNKNOWN_STATE', 'ORDER_NOT_RECORDED')),
    CONSTRAINT held_intent_settlement_status_ck CHECK (intent_status IN ('SUCCEEDED', 'EXPIRED', 'FAILED')),
    CONSTRAINT held_intent_settlement_reason_ck CHECK (length(btrim(reason)) BETWEEN 3 AND 500)
);

CREATE TRIGGER held_intent_settlement_immutable
    BEFORE UPDATE OR DELETE
    ON payments.held_intent_settlement
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.held_intent_settlement FROM "${app_role}";
