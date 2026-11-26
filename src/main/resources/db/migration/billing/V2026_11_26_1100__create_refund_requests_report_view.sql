-- View de leitura dos pedidos de reembolso para relatórios (M7 E17, D7 do plano; ARCHITECTURE §11 "Leitura para
-- relatórios"). Faz parte da API do módulo, como as demais views report_* do billing: o reporting lê só ela, nunca a
-- tabela interna. Uma coluna publicada não muda de nome nem de sentido; uma mudança incompatível cria outra view
-- (report_x_v2). Uma linha por pedido, em qualquer situação, sem filtro: quem consulta filtra (a pendência do
-- fechamento do dia pega os UNALLOCATED) e junta com report_folios para o número da conta.
--
-- Colunas: refund_request_id, o pedido; folio_id, a conta; payment_id, o recebimento original (ver report_payments);
-- method e deposit, a forma e a marca de sinal copiadas do original (PIX hoje; a lista pode crescer); amount
-- (numeric(14,2)), o valor pedido; refund_id, a devolução do schema payments (opaca); requested_shift_id,
-- requested_by e requested_at, o turno, o operador e o instante (timestamptz, UTC) de quem pediu; approval_id e
-- approved_by, a aprovação de superior (ambos ou nenhum); status: AWAITING_REFUND (a devolução foi pedida, o resultado
-- ainda não chegou), UNALLOCATED (a devolução foi confirmada e não coube em turno aberto nem em conta aberta: espera a
-- alocação), RECORDED (virou a linha de reembolso refund_payment_id) ou FAILED (o provedor recusou; nada foi devolvido);
-- a lista pode crescer. settled_at, o instante da confirmação ou da recusa (nulo enquanto AWAITING_REFUND);
-- failure_code, o código estável da recusa (só em FAILED); refund_payment_id, a linha de reembolso (só em RECORDED, ver
-- report_payments).
-- Fica FORA: o motivo (texto livre, pode trazer dado de pessoa), tudo do provedor e o campo de versão. Nenhum dado de
-- pessoa.
CREATE VIEW billing.report_refund_requests AS
SELECT r.id AS refund_request_id,
       r.folio_id,
       r.payment_id,
       r.method,
       r.deposit,
       r.amount,
       r.refund_id,
       r.requested_shift_id,
       r.requested_by,
       r.requested_at,
       r.approval_id,
       r.approved_by,
       r.status,
       r.settled_at,
       r.failure_code,
       r.refund_payment_id
FROM billing.refund_request r;

-- Privilégios (como as demais views report_*): o ALTER DEFAULT PRIVILEGES da pasta também vale para views e daria DML
-- ao papel da aplicação; ele só lê. A view roda com os privilégios do dono (sem security_invoker).
GRANT SELECT ON billing.report_refund_requests TO "${app_role}";
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON billing.report_refund_requests FROM "${app_role}";
