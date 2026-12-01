-- Estorno do cartão TEF (M7 E25, ARCHITECTURE §12.2; RN-03).
--
-- O TEF não tem provedor a chamar: o estorno é uma devolução de payments.refund (a mesma da E16), sem payments.refund_check
-- e sem payments.provider_request, que só espera o reporte do terminal. payments.tef_refund marca a devolução como de
-- estorno TEF e guarda o prazo do reporte (expires_at = o pedido + zeny.payments.tef.intent-validity), depois do qual o
-- job do TEF a recusa. A linha é append-only (RN-03): nunca é editada nem apagada; quem muda é a devolução.
CREATE TABLE payments.tef_refund
(
    refund_id  UUID                     NOT NULL,
    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT tef_refund_pk PRIMARY KEY (refund_id),
    CONSTRAINT tef_refund_refund_fk FOREIGN KEY (refund_id) REFERENCES payments.refund (id)
);

-- A seleção do job do TEF: as de prazo vencido, as mais vencidas primeiro; a seleção filtra payments.refund.status =
-- 'REQUESTED'. Na escala de 30 UHs, o histórico vencido que a varredura ainda percorre é irrelevante.
CREATE INDEX tef_refund_expires_idx ON payments.tef_refund (expires_at, refund_id);

CREATE TRIGGER tef_refund_immutable
    BEFORE UPDATE OR DELETE
    ON payments.tef_refund
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.tef_refund FROM "${app_role}";
