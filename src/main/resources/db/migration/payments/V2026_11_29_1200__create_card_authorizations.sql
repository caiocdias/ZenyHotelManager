-- Pré-autorização de cartão no TEF (M7 E19, ARCHITECTURE §12.2; RN-03, RNF-10).
--
-- payments.card_authorization é o agregado próprio da pré-autorização: não é intenção de pagamento e nunca confirma
-- uma (não publica PaymentSucceeded). O destino (purpose, target_*) é opaco, como na intenção; o valor pré-autorizado
-- é amount; report_expires_at é a janela em que o terminal pode reportar o resultado (depois dela o job do TEF a vence)
-- e valid_until, a validade da pré-autorização aprovada. Os dados do terminal (terminal_id, nsu, authorization_code,
-- acquirer, brand, last4) vêm do reporte aprovado, que fica em payments.card_authorization_report. Nunca o número do
-- cartão nem o CVV: não existe coluna para eles. O que a captura e a liberação (Task 2) acumulam fica em
-- captured_amount e released_amount, coerentes com a situação.
--
-- A linha é mutável (a situação e os valores mudam sob a trava da linha, version e updated_at sobem a cada mudança) e
-- nunca é apagada. A situação EXPIRED da leitura de uma AUTHORIZED vencida não é gravada.
CREATE TABLE payments.card_authorization
(
    id                 UUID                     NOT NULL,
    purpose            VARCHAR(60)              NOT NULL,
    target_type        VARCHAR(60)              NOT NULL,
    target_id          UUID                     NOT NULL,
    amount             NUMERIC(14, 2)           NOT NULL,
    mode               VARCHAR(20)              NOT NULL,
    status             VARCHAR(20)              NOT NULL,
    report_expires_at  TIMESTAMP WITH TIME ZONE NOT NULL,
    valid_until        TIMESTAMP WITH TIME ZONE,
    terminal_id        VARCHAR(32),
    acquirer           VARCHAR(30),
    nsu                VARCHAR(20),
    authorization_code VARCHAR(20),
    brand              VARCHAR(20),
    last4              CHAR(4),
    captured_amount    NUMERIC(14, 2)           NOT NULL DEFAULT 0,
    released_amount    NUMERIC(14, 2)           NOT NULL DEFAULT 0,
    created_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    created_by         UUID,
    updated_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    version            BIGINT                   NOT NULL,
    CONSTRAINT card_authorization_pk PRIMARY KEY (id),
    CONSTRAINT card_authorization_purpose_ck CHECK (purpose ~ '^[a-z][a-z0-9]*\.[a-z][a-z0-9-]*$'),
    CONSTRAINT card_authorization_target_type_ck CHECK (target_type ~ '^[a-z][a-z0-9]*\.[a-z][a-z0-9-]*$'),
    CONSTRAINT card_authorization_amount_ck CHECK (amount > 0),
    CONSTRAINT card_authorization_mode_ck CHECK (mode IN ('TEF')),
    CONSTRAINT card_authorization_status_ck CHECK (status IN
        ('PENDING', 'AUTHORIZED', 'DECLINED', 'EXPIRED', 'CAPTURED', 'RELEASED')),
    CONSTRAINT card_authorization_terminal_ck CHECK (terminal_id IS NULL OR (terminal_id ~ '^[A-Z0-9_-]{1,32}$'
        AND length(regexp_replace(terminal_id, '[^0-9]', '', 'g')) <= 12)),
    CONSTRAINT card_authorization_acquirer_ck CHECK (acquirer IS NULL OR (acquirer ~ '^[A-Z0-9_]{1,30}$'
        AND length(regexp_replace(acquirer, '[^0-9]', '', 'g')) <= 12)),
    -- Os formatos do M3 e da E03 (payments.card_transaction).
    CONSTRAINT card_authorization_nsu_ck CHECK (nsu IS NULL OR
        (nsu ~ '^[A-Z0-9]{1,20}$' AND length(regexp_replace(nsu, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_authorization_authorization_ck CHECK (authorization_code IS NULL OR
        (authorization_code ~ '^[A-Z0-9]{1,20}$'
            AND length(regexp_replace(authorization_code, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_authorization_brand_ck CHECK (brand IS NULL OR brand ~ '^[A-Z][A-Z ]{0,19}$'),
    CONSTRAINT card_authorization_last4_ck CHECK (last4 IS NULL OR last4 ~ '^[0-9]{4}$'),
    CONSTRAINT card_authorization_values_ck CHECK (
        captured_amount >= 0 AND released_amount >= 0 AND captured_amount + released_amount <= amount),
    -- Os valores pela situação: nada capturado nem liberado até a captura; CAPTURED captura algo e libera a sobra;
    -- RELEASED libera tudo.
    CONSTRAINT card_authorization_coherence_ck CHECK (
        (status IN ('PENDING', 'AUTHORIZED', 'DECLINED', 'EXPIRED') AND captured_amount = 0 AND released_amount = 0)
            OR (status = 'CAPTURED' AND captured_amount > 0 AND captured_amount + released_amount = amount)
            OR (status = 'RELEASED' AND captured_amount = 0 AND released_amount = amount)),
    -- Os dados do terminal e a validade só existem depois do reporte aprovado.
    CONSTRAINT card_authorization_approval_ck CHECK (
        (status IN ('PENDING', 'DECLINED')
            AND valid_until IS NULL AND terminal_id IS NULL AND nsu IS NULL)
            OR (status = 'EXPIRED' AND (valid_until IS NULL) = (nsu IS NULL) AND (terminal_id IS NULL) = (nsu IS NULL))
            OR (status IN ('AUTHORIZED', 'CAPTURED', 'RELEASED')
            AND valid_until IS NOT NULL AND terminal_id IS NOT NULL AND nsu IS NOT NULL))
);

-- A seleção do job do TEF: as PENDING com a janela do reporte vencida.
CREATE INDEX card_authorization_pending_idx ON payments.card_authorization (report_expires_at, id)
    WHERE status = 'PENDING';

CREATE INDEX card_authorization_target_idx ON payments.card_authorization (target_type, target_id);

-- A linha nunca é apagada, nem pelo dono do schema.
CREATE TRIGGER card_authorization_never_deleted
    BEFORE DELETE
    ON payments.card_authorization
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();

-- O que o terminal reportou da pré-autorização (kind PRE_AUTHORIZATION) e da liberação (kind RELEASE, Task 2): o mesmo
-- desenho de payments.card_transaction (RN-03: append-only, a correção é linha nova). outcome é o que o reporte fez:
-- RECORDED (aplicado à pré-autorização), DISCREPANCY (aprovado com a pré-autorização final ou já aprovada, gravado e
-- sem efeito) ou DECLINED.
CREATE TABLE payments.card_authorization_report
(
    id                 UUID                     NOT NULL,
    authorization_id   UUID                     NOT NULL,
    kind               VARCHAR(20)              NOT NULL,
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
    CONSTRAINT card_authorization_report_pk PRIMARY KEY (id),
    CONSTRAINT card_authorization_report_authorization_fk FOREIGN KEY (authorization_id)
        REFERENCES payments.card_authorization (id),
    CONSTRAINT card_authorization_report_kind_ck CHECK (kind IN ('PRE_AUTHORIZATION', 'RELEASE')),
    CONSTRAINT card_authorization_report_terminal_ck CHECK (terminal_id ~ '^[A-Z0-9_-]{1,32}$'
        AND length(regexp_replace(terminal_id, '[^0-9]', '', 'g')) <= 12),
    CONSTRAINT card_authorization_report_acquirer_ck CHECK (acquirer IS NULL OR (acquirer ~ '^[A-Z0-9_]{1,30}$'
        AND length(regexp_replace(acquirer, '[^0-9]', '', 'g')) <= 12)),
    CONSTRAINT card_authorization_report_nsu_ck CHECK (nsu IS NULL OR
        (nsu ~ '^[A-Z0-9]{1,20}$' AND length(regexp_replace(nsu, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_authorization_report_authorization_code_ck CHECK (authorization_code IS NULL OR
        (authorization_code ~ '^[A-Z0-9]{1,20}$'
            AND length(regexp_replace(authorization_code, '[^0-9]', '', 'g')) < 13)),
    CONSTRAINT card_authorization_report_brand_ck CHECK (brand IS NULL OR brand ~ '^[A-Z][A-Z ]{0,19}$'),
    CONSTRAINT card_authorization_report_last4_ck CHECK (last4 IS NULL OR last4 ~ '^[0-9]{4}$'),
    CONSTRAINT card_authorization_report_amount_ck CHECK (amount > 0),
    CONSTRAINT card_authorization_report_result_ck CHECK (result IN ('APPROVED', 'DECLINED')),
    CONSTRAINT card_authorization_report_outcome_ck CHECK (outcome IN ('RECORDED', 'DISCREPANCY', 'DECLINED')),
    CONSTRAINT card_authorization_report_decline_code_ck CHECK (decline_code IS NULL OR decline_code ~ '^[0-9A-Z]{1,6}$'),
    CONSTRAINT card_authorization_report_coherence_ck CHECK (
        (result = 'APPROVED' AND nsu IS NOT NULL AND decline_code IS NULL AND outcome IN ('RECORDED', 'DISCREPANCY'))
            OR (result = 'DECLINED' AND outcome = 'DECLINED'))
);

-- O mesmo NSU no mesmo terminal e tipo é um reporte só (a idempotência); a corrida entre dois reportes do mesmo par
-- termina neste índice.
CREATE UNIQUE INDEX card_authorization_report_terminal_nsu_uk
    ON payments.card_authorization_report (terminal_id, nsu, kind) WHERE nsu IS NOT NULL;

CREATE INDEX card_authorization_report_authorization_idx
    ON payments.card_authorization_report (authorization_id, reported_at);

CREATE TRIGGER card_authorization_report_immutable
    BEFORE UPDATE OR DELETE
    ON payments.card_authorization_report
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.card_authorization_report FROM "${app_role}";
