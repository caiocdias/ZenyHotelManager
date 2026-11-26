-- Pedido de reembolso integrado na conta (E17 do M7, D1 do plano; SPEC §5.10 RF-CTA-15, RN-03, RN-12): o que a
-- recepção pediu para devolver, pelo provedor, de um recebimento que entrou por ele (hoje só o Pix). billing.payment
-- continua só inserido (RN-03) e a linha de reembolso só nasce da devolução confirmada; este pedido é uma linha de
-- fluxo mutável (a situação), como o receipt_request, e nunca é apagada.
--
-- Situações: AWAITING_REFUND (a devolução foi pedida ao payments, ainda sem resultado), UNALLOCATED (a devolução foi
-- confirmada e não coube em turno aberto nem em conta aberta: espera a alocação), RECORDED (virou a linha de reembolso,
-- de refund_payment_id) e FAILED (o provedor recusou a devolução; nada é devolvido, o valor volta ao reembolsável).
-- Transições: AWAITING_REFUND -> RECORDED | UNALLOCATED | FAILED e UNALLOCATED -> RECORDED.
--
-- Colunas: id; folio_id, a conta; payment_id, o recebimento original (FK composta com a conta); method e deposit,
-- copiados do original, para a linha de reembolso repetir a forma e a marca (check_payment_refund); amount, o valor
-- pedido; reason, o motivo (texto livre, normalizado; vai à linha de reembolso, nunca à trilha nem à view report_*);
-- refund_id, a devolução do schema payments (opaca, sem FK entre schemas, uma por pedido); requested_shift_id,
-- requested_by e requested_at, o turno, o operador e o instante de quem pediu; approval_id e approved_by, a aprovação
-- de superior (ambos ou nenhum); status; settled_at, o instante da confirmação ou da recusa (o do evento);
-- failure_code, o código estável da recusa (só em FAILED); refund_payment_id, a linha de reembolso registrada (só em
-- RECORDED); version, a versão otimista. Nenhum dado do provedor fica aqui.
CREATE TABLE billing.refund_request
(
    id                 UUID                     NOT NULL,
    folio_id           UUID                     NOT NULL,
    payment_id         UUID                     NOT NULL,
    method             VARCHAR(20)              NOT NULL,
    deposit            BOOLEAN                  NOT NULL,
    amount             NUMERIC(14, 2)           NOT NULL,
    reason             VARCHAR(200)             NOT NULL,
    refund_id          UUID                     NOT NULL,
    requested_shift_id UUID                     NOT NULL,
    requested_by       UUID                     NOT NULL,
    requested_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    approval_id        UUID,
    approved_by        UUID,
    status             VARCHAR(20)              NOT NULL,
    settled_at         TIMESTAMP WITH TIME ZONE,
    failure_code       VARCHAR(40),
    refund_payment_id  UUID,
    version            BIGINT                   NOT NULL,
    CONSTRAINT refund_request_pk PRIMARY KEY (id),
    CONSTRAINT refund_request_refund_uk UNIQUE (refund_id),
    CONSTRAINT refund_request_refund_payment_uk UNIQUE (refund_payment_id),
    CONSTRAINT refund_request_folio_fk FOREIGN KEY (folio_id) REFERENCES billing.folio (id),
    CONSTRAINT refund_request_payment_fk FOREIGN KEY (payment_id, folio_id) REFERENCES billing.payment (id, folio_id),
    CONSTRAINT refund_request_shift_fk FOREIGN KEY (requested_shift_id) REFERENCES billing.cashier_shift (id),
    CONSTRAINT refund_request_refund_payment_fk FOREIGN KEY (refund_payment_id, folio_id)
        REFERENCES billing.payment (id, folio_id),
    CONSTRAINT refund_request_method_ck CHECK (method IN ('PIX')),
    CONSTRAINT refund_request_amount_ck CHECK (amount > 0 AND amount <= 1000000),
    CONSTRAINT refund_request_reason_ck CHECK (reason = btrim(reason) AND length(reason) BETWEEN 1 AND 200),
    CONSTRAINT refund_request_approval_ck CHECK ((approval_id IS NULL) = (approved_by IS NULL)),
    CONSTRAINT refund_request_failure_code_ck CHECK (failure_code IS NULL OR failure_code ~ '^[A-Z][A-Z0-9_]{0,39}$'),
    CONSTRAINT refund_request_status_ck CHECK (
        (status = 'AWAITING_REFUND' AND settled_at IS NULL AND failure_code IS NULL AND refund_payment_id IS NULL)
            OR (status = 'UNALLOCATED' AND settled_at IS NOT NULL AND failure_code IS NULL
                AND refund_payment_id IS NULL)
            OR (status = 'RECORDED' AND settled_at IS NOT NULL AND failure_code IS NULL
                AND refund_payment_id IS NOT NULL)
            OR (status = 'FAILED' AND settled_at IS NOT NULL AND failure_code IS NOT NULL
                AND refund_payment_id IS NULL)),
    CONSTRAINT refund_request_version_ck CHECK (version >= 0)
);

CREATE INDEX refund_request_folio_idx ON billing.refund_request (folio_id, id);
-- A soma dos pedidos em andamento de um recebimento (o reembolsável) olha só o recebimento.
CREATE INDEX refund_request_payment_idx ON billing.refund_request (payment_id);
-- A pendência do fechamento e a lista "a alocar" só olham os pedidos ainda sem linha de reembolso.
CREATE INDEX refund_request_unallocated_idx ON billing.refund_request (id) WHERE status = 'UNALLOCATED';

CREATE TRIGGER refund_request_never_deleted
    BEFORE DELETE
    ON billing.refund_request
    FOR EACH ROW
EXECUTE FUNCTION billing.refuse_delete();

-- Só a situação, o instante da resolução, o código da recusa, a linha de reembolso e a versão mudam, e só pelas
-- transições da D1; o pedido resolvido não muda mais.
CREATE FUNCTION billing.check_refund_request_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id <> OLD.id OR NEW.folio_id <> OLD.folio_id OR NEW.payment_id <> OLD.payment_id
        OR NEW.method <> OLD.method OR NEW.deposit <> OLD.deposit OR NEW.amount <> OLD.amount
        OR NEW.reason <> OLD.reason OR NEW.refund_id <> OLD.refund_id
        OR NEW.requested_shift_id <> OLD.requested_shift_id OR NEW.requested_by <> OLD.requested_by
        OR NEW.requested_at <> OLD.requested_at
        OR NEW.approval_id IS DISTINCT FROM OLD.approval_id OR NEW.approved_by IS DISTINCT FROM OLD.approved_by THEN
        RAISE EXCEPTION 'Os dados do pedido de reembolso não mudam (billing.refund_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'A versão do pedido de reembolso só avança (billing.refund_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.settled_at IS NOT NULL AND NEW.settled_at IS DISTINCT FROM OLD.settled_at THEN
        RAISE EXCEPTION 'A resolução do pedido de reembolso não é reescrita (billing.refund_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT ((OLD.status = 'AWAITING_REFUND' AND NEW.status IN ('RECORDED', 'UNALLOCATED', 'FAILED'))
        OR (OLD.status = 'UNALLOCATED' AND NEW.status = 'RECORDED')
        OR (OLD.status = NEW.status AND OLD.settled_at IS NOT DISTINCT FROM NEW.settled_at
            AND OLD.failure_code IS NOT DISTINCT FROM NEW.failure_code
            AND OLD.refund_payment_id IS NOT DISTINCT FROM NEW.refund_payment_id)) THEN
        RAISE EXCEPTION 'Transição inválida do pedido de reembolso (billing.refund_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER refund_request_update_check
    BEFORE UPDATE
    ON billing.refund_request
    FOR EACH ROW
EXECUTE FUNCTION billing.check_refund_request_update();
