-- View de leitura dos pedidos de recebimento para relatórios (M7 E15, D7 do plano; ARCHITECTURE §11 "Leitura para
-- relatórios"). Faz parte da API do módulo, como as demais views report_* do billing: o reporting lê só ela, nunca a
-- tabela interna. Uma coluna publicada não muda de nome nem de sentido; uma mudança incompatível cria outra view
-- (report_x_v2). Uma linha por pedido, em qualquer situação, sem filtro: quem consulta filtra (a pendência do
-- fechamento do dia pega os UNALLOCATED) e junta com report_folios para o número da conta.
--
-- Colunas: receipt_request_id, o pedido; folio_id, a conta; method, a forma (PIX hoje; a lista pode crescer, como o
-- Smart POS da E03); status: AWAITING_PAYMENT (a cobrança foi pedida, o pagamento ainda não chegou), UNALLOCATED (o
-- pagamento chegou e não coube em turno aberto nem em conta aberta: espera a alocação) ou RECORDED (virou o pagamento
-- payment_id); a lista pode crescer. amount (numeric(14,2)) e deposit, o valor e a marca de sinal do pedido;
-- requested_shift_id, requested_by e requested_at, o turno, o operador e o instante (timestamptz, UTC) de quem pediu;
-- confirmed_at, o instante da confirmação (nulo enquanto AWAITING_PAYMENT); payment_id, o pagamento registrado (só em
-- RECORDED, ver report_payments); payment_intent_id, a intenção de pagamento (opaca, a mesma de report_payments).
-- Fica FORA: tudo do provedor (txid, copia-e-cola, vencimento, situação da cobrança), que vive no payments, e o campo
-- de versão. Nenhum dado de pessoa.
CREATE VIEW billing.report_receipt_requests AS
SELECT r.id                AS receipt_request_id,
       r.folio_id,
       r.method,
       r.status,
       r.amount,
       r.deposit,
       r.requested_shift_id,
       r.requested_by,
       r.requested_at,
       r.confirmed_at,
       r.payment_id,
       r.payment_intent_id
FROM billing.receipt_request r;

-- Privilégios (como as demais views report_*): o ALTER DEFAULT PRIVILEGES da pasta também vale para views e daria DML
-- ao papel da aplicação; ele só lê. A view roda com os privilégios do dono (sem security_invoker).
GRANT SELECT ON billing.report_receipt_requests TO "${app_role}";
REVOKE INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON billing.report_receipt_requests FROM "${app_role}";
