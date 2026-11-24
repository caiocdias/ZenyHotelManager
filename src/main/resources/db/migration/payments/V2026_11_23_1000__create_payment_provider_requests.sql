-- Pedidos de escrita ao provedor de pagamento (M7 E14, D1 a D3 do plano; ARCHITECTURE §12; RN-03). Toda escrita no
-- provedor (criar a cobrança Pix, devolver; a operação de terminal entra na E03) vira um pedido idempotente, um por
-- recurso: uma cobrança por intenção, uma devolução por linha de payments.refund. A referência idempotente é gerada
-- pelo servidor ([a-z]{32}): o txid da intenção ou a referência da devolução, repetida em toda tentativa.
--
-- Situação: PENDING -> SENT | FAILED, FAILED -> PENDING (retry) e FAILED -> DISMISSED (dismiss); SENT e DISMISSED não
-- mudam mais. O pedido nasce pendente, sem tentativas, sem marca, sem tomada e sem resultado, e nunca é apagado.
--
-- A tomada: in_flight é a marca de escrita em curso, com o ambiente em que a escrita saiu (claimed_environment); só
-- some quando o id remoto é gravado ou quando algo prova que nada saiu, e sobrevive ao FAILED e ao retry (o banco
-- recusa a saída do FAILED que a mude: um reenvio às cegas). claim_token e claimed_until são o prazo de quem tomou o
-- pedido agora (escrita ou conciliação), gravados por compare-and-set em transação própria, e só existem no pendente
-- marcado. O motivo de falha é código estável, nunca texto do provedor; o id remoto só nos formatos da matriz da porta
-- (os mesmos do payments.integration_call.remote_ref).
--
-- A devolução do pedido é sempre da própria intenção: FK composta (refund_id, payment_intent_id) para a restrição
-- única nova (id, intent_id) de payments.refund, que vale para as devoluções que já existem (o id já é a chave).
-- Privilégios: o ALTER DEFAULT PRIVILEGES da pasta dá DML ao papel da aplicação; a exclusão é recusada pelo trigger.
ALTER TABLE payments.refund
    ADD CONSTRAINT refund_id_intent_uk UNIQUE (id, intent_id);

CREATE TABLE payments.provider_request
(
    id                    UUID                     NOT NULL,
    operation             VARCHAR(40)              NOT NULL,
    provider              VARCHAR(30)              NOT NULL,
    payment_intent_id     UUID                     NOT NULL,
    refund_id             UUID,
    idempotency_reference VARCHAR(32)              NOT NULL,
    status                VARCHAR(20)              NOT NULL,
    attempts              INTEGER                  NOT NULL,
    next_attempt_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    in_flight             BOOLEAN                  NOT NULL,
    claim_token           UUID,
    claimed_until         TIMESTAMP WITH TIME ZONE,
    claimed_environment   VARCHAR(20),
    remote_ref            VARCHAR(35),
    last_failure          VARCHAR(40),
    created_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at            TIMESTAMP WITH TIME ZONE NOT NULL,
    sent_at               TIMESTAMP WITH TIME ZONE,
    version               BIGINT                   NOT NULL,
    CONSTRAINT provider_request_pk PRIMARY KEY (id),
    CONSTRAINT provider_request_intent_fk FOREIGN KEY (payment_intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT provider_request_refund_fk FOREIGN KEY (refund_id, payment_intent_id)
        REFERENCES payments.refund (id, intent_id),
    CONSTRAINT provider_request_reference_uk UNIQUE (provider, operation, idempotency_reference),
    CONSTRAINT provider_request_operation_ck CHECK (
        operation IN ('CREATE_PIX_CHARGE', 'REFUND', 'START_TERMINAL_OPERATION')),
    CONSTRAINT provider_request_provider_ck CHECK (provider ~ '^[A-Z][A-Z0-9_]{0,29}$' AND provider <> 'MANUAL'),
    CONSTRAINT provider_request_refund_ck CHECK ((operation = 'REFUND') = (refund_id IS NOT NULL)),
    CONSTRAINT provider_request_reference_ck CHECK (idempotency_reference ~ '^[a-z]{32}$'),
    CONSTRAINT provider_request_status_ck CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'DISMISSED')),
    CONSTRAINT provider_request_attempts_ck CHECK (attempts >= 0),
    CONSTRAINT provider_request_environment_ck CHECK (
        claimed_environment IS NULL OR claimed_environment IN ('HOMOLOGATION', 'PRODUCTION')),
    CONSTRAINT provider_request_mark_ck CHECK (in_flight = (claimed_environment IS NOT NULL)),
    CONSTRAINT provider_request_claim_ck CHECK (
        (claim_token IS NULL) = (claimed_until IS NULL)
            AND (claim_token IS NULL OR (in_flight AND status = 'PENDING'))),
    CONSTRAINT provider_request_remote_ref_ck CHECK (
        remote_ref IS NULL
            OR remote_ref ~ '^[a-zA-Z0-9]{26,35}$'
            OR remote_ref ~ '^E[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'
            OR remote_ref ~ '^[a-z]{32}$'
            OR remote_ref ~ '^D[0-9]{8}[0-9]{12}[A-Za-z0-9]{11}$'),
    CONSTRAINT provider_request_last_failure_ck CHECK (last_failure IS NULL OR last_failure ~ '^[A-Z][A-Z0-9_]{0,39}$'),
    -- SENT exige o id remoto e o instante, sem a marca; FAILED exige o código da falha (a marca pode ficar).
    CONSTRAINT provider_request_outcome_ck CHECK (
        (status = 'SENT') = (remote_ref IS NOT NULL)
            AND (status = 'SENT') = (sent_at IS NOT NULL)
            AND (status <> 'SENT' OR NOT in_flight)
            AND (status <> 'FAILED' OR last_failure IS NOT NULL))
);

-- Um pedido por recurso: uma cobrança por intenção, uma devolução por linha de devolução.
CREATE UNIQUE INDEX provider_request_charge_uk ON payments.provider_request (payment_intent_id)
    WHERE operation = 'CREATE_PIX_CHARGE';
CREATE UNIQUE INDEX provider_request_refund_uk ON payments.provider_request (refund_id)
    WHERE operation = 'REFUND';

-- A fila: os pendentes por próxima tentativa.
CREATE INDEX provider_request_queue_idx ON payments.provider_request (next_attempt_at) WHERE status = 'PENDING';

-- O pedido nasce pendente, sem tentativas, sem marca, sem tomada e sem resultado.
CREATE FUNCTION payments.check_provider_request_insert() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.status <> 'PENDING' OR NEW.attempts <> 0 OR NEW.in_flight OR NEW.claimed_environment IS NOT NULL
        OR NEW.claim_token IS NOT NULL OR NEW.claimed_until IS NOT NULL OR NEW.remote_ref IS NOT NULL
        OR NEW.last_failure IS NOT NULL OR NEW.sent_at IS NOT NULL THEN
        RAISE EXCEPTION 'Pedido ao provedor nasce pendente, sem tentativa, marca nem resultado (payments.provider_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER provider_request_insert_checked
    BEFORE INSERT
    ON payments.provider_request
    FOR EACH ROW
EXECUTE FUNCTION payments.check_provider_request_insert();

-- As colunas fixas nunca mudam, e só as transições da D1, nem pelo dono: SENT e DISMISSED não mudam mais; FAILED só
-- sai pelo retry (PENDING) ou pelo dismiss (DISMISSED), sem mexer na marca nem no ambiente dela.
CREATE FUNCTION payments.check_provider_request_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.operation IS DISTINCT FROM OLD.operation
        OR NEW.provider IS DISTINCT FROM OLD.provider
        OR NEW.payment_intent_id IS DISTINCT FROM OLD.payment_intent_id
        OR NEW.refund_id IS DISTINCT FROM OLD.refund_id
        OR NEW.idempotency_reference IS DISTINCT FROM OLD.idempotency_reference
        OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
        RAISE EXCEPTION 'Coluna fixa do pedido ao provedor (payments.provider_request) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    IF OLD.status IN ('SENT', 'DISMISSED')
        OR (OLD.status = 'PENDING' AND NEW.status NOT IN ('PENDING', 'SENT', 'FAILED'))
        OR (OLD.status = 'FAILED' AND (NEW.status NOT IN ('PENDING', 'DISMISSED')
            OR NEW.in_flight IS DISTINCT FROM OLD.in_flight
            OR NEW.claimed_environment IS DISTINCT FROM OLD.claimed_environment)) THEN
        RAISE EXCEPTION 'Transição inválida do pedido ao provedor (payments.provider_request)'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER provider_request_update_checked
    BEFORE UPDATE
    ON payments.provider_request
    FOR EACH ROW
EXECUTE FUNCTION payments.check_provider_request_update();

CREATE TRIGGER provider_request_never_deleted
    BEFORE DELETE
    ON payments.provider_request
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_delete();
