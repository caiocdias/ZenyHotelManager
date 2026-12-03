-- Resolução das intenções de venda seguras (M7 E29, D2 do plano; RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- Só uma tabela nova (aditiva): a `api` anterior sobe com ela aplicada e não a lê. *Append-only*:
--
--   payments.held_intent_resolution  a decisão sobre uma intenção segura (confirmar com a prova da conciliação ou
--                                    encerrar com a prova de que nenhuma transação a paga) e a prova; uma por intenção.
--
-- A intenção só muda pela transição de estado do domínio (`PENDING -> SUCCEEDED | FAILED`); as marcas de "segura"
-- (`confirmation_discrepancy`, `terminal_operation.held_reason`) ficam intactas, e o que a intenção segura deixa de
-- segurar é derivado desta linha.
--
-- reconciliation_item_id: na confirmação, o item da prova (obrigatório); no encerramento, o item da transação que carrega
-- dinheiro sem dono, quando houver, senão nulo. Sem texto livre do provedor nem número de cartão: só ids e o motivo do
-- operador (a guarda de número de cartão é da aplicação).
CREATE TABLE payments.held_intent_resolution
(
    id                     UUID                     NOT NULL,
    intent_id              UUID                     NOT NULL,
    action                 VARCHAR(10)              NOT NULL,
    hold_reason            VARCHAR(30)              NOT NULL,
    reconciliation_run_id  UUID                     NOT NULL,
    reconciliation_item_id UUID,
    reason                 VARCHAR(500)             NOT NULL,
    resolved_by            UUID                     NOT NULL,
    approved_by            UUID,
    resolved_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT held_intent_resolution_pk PRIMARY KEY (id),
    CONSTRAINT held_intent_resolution_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT held_intent_resolution_run_fk FOREIGN KEY (reconciliation_run_id)
        REFERENCES payments.reconciliation_run (id),
    CONSTRAINT held_intent_resolution_item_fk FOREIGN KEY (reconciliation_item_id)
        REFERENCES payments.reconciliation_item (id),
    -- Uma resolução por intenção: a corrida perde neste índice.
    CONSTRAINT held_intent_resolution_intent_uk UNIQUE (intent_id),
    CONSTRAINT held_intent_resolution_action_ck CHECK (action IN ('CONFIRMED', 'CLOSED')),
    CONSTRAINT held_intent_resolution_hold_reason_ck CHECK (hold_reason IN ('AMOUNT_MISMATCH',
        'DUPLICATE_END_TO_END_ID', 'MISMATCH', 'UNKNOWN_STATE', 'ORDER_NOT_RECORDED')),
    CONSTRAINT held_intent_resolution_item_ck CHECK (action <> 'CONFIRMED' OR reconciliation_item_id IS NOT NULL),
    CONSTRAINT held_intent_resolution_reason_ck CHECK (length(btrim(reason)) BETWEEN 3 AND 500)
);

CREATE TRIGGER held_intent_resolution_immutable
    BEFORE UPDATE OR DELETE
    ON payments.held_intent_resolution
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.held_intent_resolution FROM "${app_role}";
