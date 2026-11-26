-- Pedido de recebimento na conta (E15 do M7, D1 do plano; SPEC §5.10 RF-CTA-06, 07 e 10, RN-03, H4 do M7): o que a
-- recepção pediu para receber de forma assíncrona (hoje só o Pix com cobrança no provedor), neutro quanto à forma
-- (method), para o Smart POS da E03 acrescentar a dele sem tabela nova. billing.payment continua só inserido (RN-03) e
-- só existe confirmado; este pedido é uma linha de fluxo mutável (a situação), como o turno de caixa, e nunca é
-- apagada.
--
-- Situações: AWAITING_PAYMENT (a cobrança foi pedida, o pagamento ainda não chegou), UNALLOCATED (o pagamento chegou
-- e não coube em turno aberto nem em conta aberta: espera a alocação) e RECORDED (virou o billing.payment, de
-- payment_id). Transições: AWAITING_PAYMENT -> RECORDED | UNALLOCATED e UNALLOCATED -> RECORDED. A cobrança vencida ou
-- recusada não muda o pedido (a leitura mostra a situação da intenção).
--
-- Colunas: id; folio_id, a conta; method, a forma (só PIX por enquanto); payment_intent_id, a intenção de pagamento do
-- schema payments (opaco, sem FK entre schemas), uma por pedido; amount e deposit, o valor e a marca de sinal do
-- pedido; requested_shift_id, requested_by e requested_at, o turno, o operador e o instante de quem pediu;
-- confirmed_at, o instante da confirmação (o succeededAt do evento; nulo enquanto AWAITING_PAYMENT); payment_id, o
-- pagamento registrado (só em RECORDED); version, a versão otimista. Nenhum dado do provedor, do pagador nem o
-- copia-e-cola ficam aqui: vêm do payments.
CREATE TABLE billing.receipt_request
(
    id                 UUID                     NOT NULL,
    folio_id           UUID                     NOT NULL,
    method             VARCHAR(20)              NOT NULL,
    payment_intent_id  UUID                     NOT NULL,
    amount             NUMERIC(14, 2)           NOT NULL,
    deposit            BOOLEAN                  NOT NULL,
    requested_shift_id UUID                     NOT NULL,
    requested_by       UUID                     NOT NULL,
    requested_at       TIMESTAMP WITH TIME ZONE NOT NULL,
    status             VARCHAR(20)              NOT NULL,
    confirmed_at       TIMESTAMP WITH TIME ZONE,
    payment_id         UUID,
    version            BIGINT                   NOT NULL,
    CONSTRAINT receipt_request_pk PRIMARY KEY (id),
    CONSTRAINT receipt_request_intent_uk UNIQUE (payment_intent_id),
    CONSTRAINT receipt_request_payment_uk UNIQUE (payment_id),
    CONSTRAINT receipt_request_folio_fk FOREIGN KEY (folio_id) REFERENCES billing.folio (id),
    CONSTRAINT receipt_request_shift_fk FOREIGN KEY (requested_shift_id) REFERENCES billing.cashier_shift (id),
    CONSTRAINT receipt_request_payment_fk FOREIGN KEY (payment_id, folio_id) REFERENCES billing.payment (id, folio_id),
    CONSTRAINT receipt_request_method_ck CHECK (method IN ('PIX')),
    CONSTRAINT receipt_request_amount_ck CHECK (amount > 0 AND amount <= 1000000),
    CONSTRAINT receipt_request_status_ck CHECK (
        (status = 'AWAITING_PAYMENT' AND confirmed_at IS NULL AND payment_id IS NULL)
            OR (status = 'UNALLOCATED' AND confirmed_at IS NOT NULL AND payment_id IS NULL)
            OR (status = 'RECORDED' AND confirmed_at IS NOT NULL AND payment_id IS NOT NULL)),
    CONSTRAINT receipt_request_version_ck CHECK (version >= 0)
);

CREATE INDEX receipt_request_folio_idx ON billing.receipt_request (folio_id, id);
-- A pendência do fechamento e a lista "a alocar" só olham os pedidos ainda sem pagamento registrado.
CREATE INDEX receipt_request_unallocated_idx ON billing.receipt_request (id) WHERE status = 'UNALLOCATED';

CREATE TRIGGER receipt_request_never_deleted
    BEFORE DELETE
    ON billing.receipt_request
    FOR EACH ROW
EXECUTE FUNCTION billing.refuse_delete();

-- Só a situação, o instante da confirmação, o pagamento e a versão mudam, e só pelas transições da D1; o pedido
-- registrado não muda mais.
CREATE FUNCTION billing.check_receipt_request_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id <> OLD.id OR NEW.folio_id <> OLD.folio_id OR NEW.method <> OLD.method
        OR NEW.payment_intent_id <> OLD.payment_intent_id OR NEW.amount <> OLD.amount OR NEW.deposit <> OLD.deposit
        OR NEW.requested_shift_id <> OLD.requested_shift_id OR NEW.requested_by <> OLD.requested_by
        OR NEW.requested_at <> OLD.requested_at THEN
        RAISE EXCEPTION 'Os dados do pedido de recebimento não mudam (billing.receipt_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.version <= OLD.version THEN
        RAISE EXCEPTION 'A versão do pedido de recebimento só avança (billing.receipt_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.confirmed_at IS NOT NULL AND NEW.confirmed_at IS DISTINCT FROM OLD.confirmed_at THEN
        RAISE EXCEPTION 'A confirmação do pedido de recebimento não é reescrita (billing.receipt_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    IF NOT ((OLD.status = 'AWAITING_PAYMENT' AND NEW.status IN ('RECORDED', 'UNALLOCATED'))
        OR (OLD.status = 'UNALLOCATED' AND NEW.status = 'RECORDED')
        OR (OLD.status = NEW.status AND OLD.confirmed_at IS NOT DISTINCT FROM NEW.confirmed_at
            AND OLD.payment_id IS NOT DISTINCT FROM NEW.payment_id)) THEN
        RAISE EXCEPTION 'Transição inválida do pedido de recebimento (billing.receipt_request)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER receipt_request_update_check
    BEFORE UPDATE
    ON billing.receipt_request
    FOR EACH ROW
EXECUTE FUNCTION billing.check_receipt_request_update();
