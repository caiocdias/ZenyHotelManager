-- Resolução das divergências gravadas (M7 E31; RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- Só objetos novos (aditiva): a `api` anterior sobe com ela aplicada e não os lê. *Append-only*:
--
--   payments.recorded_discrepancy_resolution  a ciência com motivo de uma divergência já gravada
--                                             (`confirmation_discrepancy`, ou `card_authorization_report` e
--                                             `tef_refund_report` com `outcome = DISCREPANCY`); uma por divergência.
--
-- A divergência original não muda: a resolução é uma linha nova, ligada ao item da conciliação que a cobria quando foi
-- resolvida (o servidor o escolhe; sem item, não há resolução). source + discrepancy_id apontam a linha de uma das três
-- tabelas (sem FK, porque o alvo varia; a aplicação confere a existência). Sem texto livre do provedor nem número de
-- cartão: só ids e o motivo do operador (a guarda de número de cartão é da aplicação).
CREATE TABLE payments.recorded_discrepancy_resolution
(
    id                     UUID                     NOT NULL,
    source                 VARCHAR(30)              NOT NULL,
    discrepancy_id         UUID                     NOT NULL,
    reconciliation_item_id UUID                     NOT NULL,
    reason                 VARCHAR(500)             NOT NULL,
    resolved_by            UUID                     NOT NULL,
    resolved_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT recorded_discrepancy_resolution_pk PRIMARY KEY (id),
    CONSTRAINT recorded_discrepancy_resolution_item_fk FOREIGN KEY (reconciliation_item_id)
        REFERENCES payments.reconciliation_item (id),
    -- Uma resolução por divergência: a corrida perde neste índice.
    CONSTRAINT recorded_discrepancy_resolution_discrepancy_uk UNIQUE (source, discrepancy_id),
    CONSTRAINT recorded_discrepancy_resolution_source_ck CHECK (source IN ('CONFIRMATION',
        'CARD_AUTHORIZATION_REPORT', 'TEF_REFUND_REPORT')),
    CONSTRAINT recorded_discrepancy_resolution_reason_ck CHECK (length(btrim(reason)) BETWEEN 3 AND 500)
);

CREATE TRIGGER recorded_discrepancy_resolution_immutable
    BEFORE UPDATE OR DELETE
    ON payments.recorded_discrepancy_resolution
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.recorded_discrepancy_resolution FROM "${app_role}";

-- A ligação de cada divergência ao item da conciliação procura por estas colunas (uma consulta indexada por chave).
CREATE INDEX reconciliation_item_intent_idx ON payments.reconciliation_item (intent_id);
CREATE INDEX reconciliation_item_card_transaction_idx ON payments.reconciliation_item (card_transaction_id);
CREATE INDEX reconciliation_item_reference_idx ON payments.reconciliation_item (transaction_kind, provider_reference);
CREATE INDEX reconciliation_item_our_reference_idx ON payments.reconciliation_item (provider_our_reference);
-- As divergências dos reportes, sem varrer os gravados.
CREATE INDEX card_authorization_report_discrepancy_idx ON payments.card_authorization_report (id)
    WHERE outcome = 'DISCREPANCY';
CREATE INDEX tef_refund_report_discrepancy_idx ON payments.tef_refund_report (id) WHERE outcome = 'DISCREPANCY';
