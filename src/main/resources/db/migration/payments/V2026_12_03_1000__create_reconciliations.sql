-- Conciliação de pagamentos (M7 E05, D4 a D8 do plano; RF-PAG-05, RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- Só tabelas novas (aditiva): a `api` anterior sobe com ela aplicada e não as lê. Três tabelas *append-only*:
--
--   payments.reconciliation_run         uma execução (período, provedor, fonte, contagens); nunca muda.
--   payments.reconciliation_item        o resultado de cada par casado ou divergente; nunca muda. "Conferida" (a venda TEF
--                                       casada) é derivada de um item MATCHED, não um UPDATE na venda.
--   payments.reconciliation_resolution  a ciência com motivo de uma divergência; no máximo uma por divergence_key, o que
--                                       faz a execução seguinte do mesmo período já mostrá-la resolvida.
--
-- Nada aqui guarda texto livre do provedor nem número de cartão (RNF-10): as referências seguem os formatos do
-- endToEndId e do cartão (nunca 13 dígitos ou mais).
--
-- divergence_key é estável e versionada (KDoc de ReconciliationItem): do nosso lado `v1:<result>:<id>`; do lado do
-- provedor `v1:<result>:<provider>:<acquirer ou ->:<kind>:<reference>:<data local>`.
CREATE TABLE payments.reconciliation_run
(
    id                 UUID                     NOT NULL,
    provider           VARCHAR(30)              NOT NULL,
    acquirer           VARCHAR(30),
    include_unassigned BOOLEAN                  NOT NULL,
    source             VARCHAR(20)              NOT NULL,
    statement_format   VARCHAR(32),
    period_from        DATE                     NOT NULL,
    period_to          DATE                     NOT NULL,
    timezone           VARCHAR(64)              NOT NULL,
    window_start       TIMESTAMP WITH TIME ZONE NOT NULL,
    window_end         TIMESTAMP WITH TIME ZONE NOT NULL,
    transaction_count  INTEGER                  NOT NULL,
    out_of_scope_count INTEGER                  NOT NULL,
    matched_count      INTEGER                  NOT NULL,
    divergence_count   INTEGER                  NOT NULL,
    executed_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    executed_by        UUID,
    CONSTRAINT reconciliation_run_pk PRIMARY KEY (id),
    CONSTRAINT reconciliation_run_provider_ck CHECK (provider ~ '^[A-Z][A-Z0-9_]{0,29}$'),
    CONSTRAINT reconciliation_run_acquirer_ck CHECK (acquirer IS NULL OR (acquirer ~ '^[A-Z0-9_]{1,30}$'
        AND length(regexp_replace(acquirer, '[^0-9]', '', 'g')) <= 12)),
    CONSTRAINT reconciliation_run_source_ck CHECK (source IN ('PROVIDER', 'STATEMENT')),
    CONSTRAINT reconciliation_run_format_ck CHECK ((source = 'STATEMENT') = (statement_format IS NOT NULL)
        AND (statement_format IS NULL OR statement_format ~ '^[a-z][a-z0-9-]{0,31}$')),
    CONSTRAINT reconciliation_run_period_ck CHECK (period_to >= period_from AND period_to - period_from < 31),
    CONSTRAINT reconciliation_run_window_ck CHECK (window_end > window_start),
    CONSTRAINT reconciliation_run_counts_ck CHECK (transaction_count >= 0 AND out_of_scope_count >= 0
        AND matched_count >= 0 AND divergence_count >= 0)
);

CREATE INDEX reconciliation_run_provider_idx ON payments.reconciliation_run (provider, source, period_to DESC);

CREATE TABLE payments.reconciliation_item
(
    id                    UUID           NOT NULL,
    run_id                UUID           NOT NULL,
    result                VARCHAR(30)    NOT NULL,
    divergence_key        VARCHAR(200),
    intent_id             UUID,
    card_transaction_id   UUID,
    transaction_kind      VARCHAR(10)    NOT NULL,
    provider_reference    VARCHAR(40),
    provider_our_reference VARCHAR(64),
    provider_amount       NUMERIC(14, 2),
    provider_occurred_at  TIMESTAMP WITH TIME ZONE,
    recorded_amount       NUMERIC(14, 2),
    recorded_at           TIMESTAMP WITH TIME ZONE,
    CONSTRAINT reconciliation_item_pk PRIMARY KEY (id),
    CONSTRAINT reconciliation_item_run_fk FOREIGN KEY (run_id) REFERENCES payments.reconciliation_run (id),
    CONSTRAINT reconciliation_item_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT reconciliation_item_card_transaction_fk FOREIGN KEY (card_transaction_id)
        REFERENCES payments.card_transaction (id),
    CONSTRAINT reconciliation_item_result_ck CHECK (result IN ('MATCHED', 'AMOUNT_MISMATCH',
        'PAYMENT_WITHOUT_TRANSACTION', 'TRANSACTION_WITHOUT_PAYMENT', 'TEF_UNVERIFIED_UNMATCHED')),
    CONSTRAINT reconciliation_item_kind_ck CHECK (transaction_kind IN ('PIX', 'CARD')),
    -- A referência do provedor segue o formato do tipo (no cartão, o mesmo de card_transaction.provider_payment_id);
    -- a guarda de número de cartão (RNF-10) é da aplicação, pelo Luhn.
    CONSTRAINT reconciliation_item_reference_ck CHECK (provider_reference IS NULL OR
        (transaction_kind = 'PIX' AND provider_reference ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$')
        OR (transaction_kind = 'CARD' AND provider_reference ~ '^[A-Z0-9]{1,40}$')),
    CONSTRAINT reconciliation_item_our_reference_ck CHECK (provider_our_reference IS NULL OR
        provider_our_reference ~ '^[A-Za-z0-9_-]{1,64}$'),
    CONSTRAINT reconciliation_item_amounts_ck CHECK ((provider_amount IS NULL OR provider_amount > 0)
        AND (recorded_amount IS NULL OR recorded_amount > 0)),
    -- Pix: a intenção e nenhuma transação de cartão; cartão: a transação de cartão (a intenção é a dela).
    CONSTRAINT reconciliation_item_owner_ck CHECK (
        (card_transaction_id IS NULL AND (transaction_kind = 'PIX' OR intent_id IS NULL))
            OR (transaction_kind = 'CARD' AND intent_id IS NOT NULL)),
    -- Os nulos coerentes com o resultado: o lado do provedor (referência, valor e horário) e o nosso lado (a intenção ou a
    -- transação, o valor e o horário gravados) juntos ou nenhum; a chave só no divergente.
    CONSTRAINT reconciliation_item_coherence_ck CHECK (
        (result = 'MATCHED' AND divergence_key IS NULL
            AND provider_reference IS NOT NULL AND provider_amount IS NOT NULL AND provider_occurred_at IS NOT NULL
            AND recorded_amount IS NOT NULL AND recorded_at IS NOT NULL
            AND (intent_id IS NOT NULL OR card_transaction_id IS NOT NULL)
            AND provider_amount = recorded_amount)
            OR (result = 'AMOUNT_MISMATCH' AND divergence_key IS NOT NULL
                AND provider_reference IS NOT NULL AND provider_amount IS NOT NULL
                AND provider_occurred_at IS NOT NULL
                AND recorded_amount IS NOT NULL AND recorded_at IS NOT NULL
                AND (intent_id IS NOT NULL OR card_transaction_id IS NOT NULL)
                AND provider_amount <> recorded_amount)
            OR (result IN ('PAYMENT_WITHOUT_TRANSACTION', 'TEF_UNVERIFIED_UNMATCHED') AND divergence_key IS NOT NULL
                AND provider_reference IS NULL AND provider_our_reference IS NULL AND provider_amount IS NULL
                AND provider_occurred_at IS NULL
                AND recorded_amount IS NOT NULL AND recorded_at IS NOT NULL
                AND (intent_id IS NOT NULL OR card_transaction_id IS NOT NULL))
            OR (result = 'TRANSACTION_WITHOUT_PAYMENT' AND divergence_key IS NOT NULL
                AND provider_reference IS NOT NULL AND provider_amount IS NOT NULL
                AND provider_occurred_at IS NOT NULL
                AND intent_id IS NULL AND card_transaction_id IS NULL
                AND recorded_amount IS NULL AND recorded_at IS NULL)),
    CONSTRAINT reconciliation_item_tef_ck CHECK (result <> 'TEF_UNVERIFIED_UNMATCHED'
        OR (transaction_kind = 'CARD' AND card_transaction_id IS NOT NULL)),
    CONSTRAINT reconciliation_item_key_ck CHECK (divergence_key IS NULL OR divergence_key ~ '^v1:[A-Z_]+:[A-Za-z0-9_:.-]{1,160}$')
);

CREATE INDEX reconciliation_item_run_idx ON payments.reconciliation_item (run_id);
CREATE INDEX reconciliation_item_key_idx ON payments.reconciliation_item (divergence_key);
-- A venda TEF conferida: o primeiro item MATCHED dela (D8).
CREATE INDEX reconciliation_item_matched_card_idx ON payments.reconciliation_item (card_transaction_id)
    WHERE result = 'MATCHED';

CREATE TABLE payments.reconciliation_resolution
(
    id             UUID                     NOT NULL,
    divergence_key VARCHAR(200)             NOT NULL,
    item_id        UUID                     NOT NULL,
    reason         VARCHAR(500)             NOT NULL,
    resolved_by    UUID                     NOT NULL,
    resolved_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT reconciliation_resolution_pk PRIMARY KEY (id),
    CONSTRAINT reconciliation_resolution_item_fk FOREIGN KEY (item_id) REFERENCES payments.reconciliation_item (id),
    CONSTRAINT reconciliation_resolution_key_uk UNIQUE (divergence_key),
    CONSTRAINT reconciliation_resolution_reason_ck CHECK (length(btrim(reason)) BETWEEN 3 AND 500)
);

CREATE INDEX reconciliation_resolution_item_idx ON payments.reconciliation_resolution (item_id);

CREATE TRIGGER reconciliation_run_immutable
    BEFORE UPDATE OR DELETE
    ON payments.reconciliation_run
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

CREATE TRIGGER reconciliation_item_immutable
    BEFORE UPDATE OR DELETE
    ON payments.reconciliation_item
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

CREATE TRIGGER reconciliation_resolution_immutable
    BEFORE UPDATE OR DELETE
    ON payments.reconciliation_resolution
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML às tabelas novas: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.reconciliation_run FROM "${app_role}";
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.reconciliation_item FROM "${app_role}";
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.reconciliation_resolution FROM "${app_role}";
