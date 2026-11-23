-- Registro das chamadas aos provedores de pagamento integrados (M7 E01, D10 do plano, ARCHITECTURE §12): uma linha
-- por chamada HTTP, append-only, gravada em transação própria. Não tem coluna de texto livre: a mensagem do provedor
-- pode ecoar dado do pagador ou a credencial, e uma tabela que não admite expurgo não pode guardá-la. Só o provedor, a
-- operação, o ambiente, o resultado, o status HTTP, a duração e referências opacas: a nossa (correlation_ref, o id do
-- pedido ou da intenção) e a do provedor (remote_ref), esta só nos formatos que a matriz da porta lista por operação
-- (docs/payments/provider-port-matrix.md): o txid do BCB, o endToEndId, o id de devolução gerado pelo servidor e o rtrId.
CREATE TABLE payments.integration_call
(
    id              BIGINT GENERATED ALWAYS AS IDENTITY,
    provider        VARCHAR(30)              NOT NULL,
    operation       VARCHAR(40)              NOT NULL,
    environment     VARCHAR(20)              NOT NULL,
    outcome         VARCHAR(40)              NOT NULL,
    http_status     INTEGER,
    duration_ms     BIGINT                   NOT NULL,
    correlation_ref VARCHAR(100),
    remote_ref      VARCHAR(35),
    occurred_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT integration_call_pk PRIMARY KEY (id),
    CONSTRAINT integration_call_provider_ck CHECK (provider ~ '^[A-Z][A-Z0-9_]{0,29}$' AND provider <> 'MANUAL'),
    CONSTRAINT integration_call_operation_ck CHECK (operation ~ '^[A-Za-z]{1,40}$'),
    CONSTRAINT integration_call_environment_ck CHECK (environment IN ('HOMOLOGATION', 'PRODUCTION')),
    CONSTRAINT integration_call_outcome_ck CHECK (outcome ~ '^[A-Z_]{1,40}$'),
    CONSTRAINT integration_call_http_status_ck CHECK (http_status IS NULL OR http_status BETWEEN 100 AND 599),
    CONSTRAINT integration_call_duration_ck CHECK (duration_ms >= 0),
    CONSTRAINT integration_call_correlation_ck CHECK (
        correlation_ref IS NULL OR correlation_ref ~ '^[A-Za-z0-9._-]{1,100}$'),
    CONSTRAINT integration_call_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$')
);

-- O status e as métricas leem o último sucesso e a última falha de um provedor num ambiente.
CREATE INDEX integration_call_provider_env_outcome_idx
    ON payments.integration_call (provider, environment, outcome, occurred_at DESC);

CREATE TRIGGER integration_call_immutable
    BEFORE UPDATE OR DELETE
    ON payments.integration_call
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.integration_call FROM "${app_role}";
