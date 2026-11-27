-- Transação de cartão do TEF (M7 E03, D2 do plano; RN-03, RNF-10; ARCHITECTURE §12.2).
--
-- payments.card_transaction guarda o que o cliente TEF reportou de uma venda no terminal: o terminal, o adquirente, o
-- NSU, a autorização, a bandeira, os 4 últimos dígitos, o valor e o resultado. Nunca o número do cartão nem o CVV
-- (RNF-10): não existe coluna para eles. Uma intenção pode ter várias transações (SPEC §8.2.8), mas só uma RECORDED
-- (a que o billing registra como pagamento). Append-only (RN-03): a correção é linha nova.
--
-- mode e kind nascem só com TEF e SALE; as etapas seguintes (E18, E19) trocam o CHECK para acrescentar os valores
-- delas. outcome é o que o reporte fez: RECORDED (confirmou a intenção), DISCREPANCY (aprovado depois de a intenção
-- ter ficado final, para a conciliação) ou DECLINED.
CREATE TABLE payments.card_transaction
(
    id                 UUID                     NOT NULL,
    intent_id          UUID                     NOT NULL,
    mode               VARCHAR(20)              NOT NULL,
    kind               VARCHAR(20)              NOT NULL,
    source             VARCHAR(20)              NOT NULL,
    terminal_id        VARCHAR(32)              NOT NULL,
    acquirer           VARCHAR(30),
    nsu                VARCHAR(20),
    authorization_code VARCHAR(20),
    brand              VARCHAR(20),
    last4              CHAR(4),
    amount             NUMERIC(14, 2)           NOT NULL,
    result             VARCHAR(20)              NOT NULL,
    outcome            VARCHAR(20)              NOT NULL,
    decline_code       VARCHAR(6),
    reported_by        UUID,
    reported_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT card_transaction_pk PRIMARY KEY (id),
    CONSTRAINT card_transaction_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT card_transaction_mode_ck CHECK (mode IN ('TEF')),
    CONSTRAINT card_transaction_kind_ck CHECK (kind IN ('SALE')),
    CONSTRAINT card_transaction_source_ck CHECK (source IN ('CLIENT_REPORT')),
    CONSTRAINT card_transaction_terminal_ck CHECK (terminal_id ~ '^[A-Z0-9_-]{1,32}$'
        AND length(regexp_replace(terminal_id, '[^0-9]', '', 'g')) <= 12),
    CONSTRAINT card_transaction_acquirer_ck CHECK (acquirer IS NULL OR (acquirer ~ '^[A-Z0-9_]{1,30}$'
            AND length(regexp_replace(acquirer, '[^0-9]', '', 'g')) <= 12)),
    -- Os formatos do M3 (billing.payment): até 20 letras e dígitos, no máximo 12 dígitos (um número de cartão tem 13 ou
    -- mais), bandeira só de letras e espaços e exatamente 4 dígitos finais.
    CONSTRAINT card_transaction_nsu_ck CHECK (nsu IS NULL OR
        (nsu ~ '^[A-Z0-9]{1,20}$' AND length(regexp_replace(nsu, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_transaction_authorization_ck CHECK (authorization_code IS NULL OR
        (authorization_code ~ '^[A-Z0-9]{1,20}$'
            AND length(regexp_replace(authorization_code, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_transaction_brand_ck CHECK (brand IS NULL OR brand ~ '^[A-Z][A-Z ]{0,19}$'),
    CONSTRAINT card_transaction_last4_ck CHECK (last4 IS NULL OR last4 ~ '^[0-9]{4}$'),
    CONSTRAINT card_transaction_amount_ck CHECK (amount > 0),
    CONSTRAINT card_transaction_result_ck CHECK (result IN ('APPROVED', 'DECLINED')),
    CONSTRAINT card_transaction_outcome_ck CHECK (outcome IN ('RECORDED', 'DISCREPANCY', 'DECLINED')),
    CONSTRAINT card_transaction_decline_code_ck CHECK (decline_code IS NULL OR decline_code ~ '^[0-9A-Z]{1,6}$'),
    -- Aprovado: tem NSU, nunca código de recusa e é RECORDED ou DISCREPANCY. Recusado: sempre DECLINED (o NSU é
    -- opcional: uma recusa pode vir sem ele).
    CONSTRAINT card_transaction_coherence_ck CHECK (
        (result = 'APPROVED' AND nsu IS NOT NULL AND decline_code IS NULL AND outcome IN ('RECORDED', 'DISCREPANCY'))
            OR (result = 'DECLINED' AND outcome = 'DECLINED'))
);

-- O mesmo NSU no mesmo terminal e tipo é uma transação só (a idempotência do reporte); a corrida entre dois reportes
-- do mesmo par termina neste índice. NSU em terminais diferentes são transações diferentes.
CREATE UNIQUE INDEX card_transaction_terminal_nsu_uk ON payments.card_transaction (terminal_id, nsu, kind)
    WHERE nsu IS NOT NULL;

-- Uma transação RECORDED por intenção: o billing registra o pagamento por ela.
CREATE UNIQUE INDEX card_transaction_recorded_uk ON payments.card_transaction (intent_id)
    WHERE outcome = 'RECORDED';

CREATE INDEX card_transaction_intent_idx ON payments.card_transaction (intent_id, reported_at);

CREATE TRIGGER card_transaction_immutable
    BEFORE UPDATE OR DELETE
    ON payments.card_transaction
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.card_transaction FROM "${app_role}";
