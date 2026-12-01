-- Pedido de caução por cartão integrada na conta (M7 E04, D1; RN-03, RNF-10). Liga a conta à pré-autorização do
-- `payments` (TEF ou Smart POS): só o vínculo e o valor pedido ficam aqui; a situação, a validade, o capturado, o
-- liberado, os dados do cartão e o envio ao terminal são lidos do `payments` (`card_authorization_id` é opaco, sem
-- chave estrangeira entre schemas). A linha nunca muda nem é apagada.
-- Rollback: a tabela é nova e aditiva; voltar a `api` à versão anterior a deixa sem leitor, e removê-la
-- (DROP TABLE) perde o vínculo conta -> pré-autorização das cauções já pedidas.
CREATE TABLE billing.card_authorization_request
(
    id                    UUID                     NOT NULL,
    folio_id              UUID                     NOT NULL,
    card_authorization_id UUID                     NOT NULL,
    amount                NUMERIC(14, 2)           NOT NULL,
    requested_by          UUID                     NOT NULL,
    requested_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT card_authorization_request_pk PRIMARY KEY (id),
    CONSTRAINT card_authorization_request_authorization_uk UNIQUE (card_authorization_id),
    CONSTRAINT card_authorization_request_folio_fk FOREIGN KEY (folio_id) REFERENCES billing.folio (id),
    CONSTRAINT card_authorization_request_amount_ck CHECK (amount >= 0.01 AND amount <= 1000000)
);

CREATE INDEX card_authorization_request_folio_idx ON billing.card_authorization_request (folio_id, id);

CREATE TRIGGER card_authorization_request_immutable
    BEFORE UPDATE OR DELETE
    ON billing.card_authorization_request
    FOR EACH ROW
EXECUTE FUNCTION billing.refuse_cash_record_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE billing.card_authorization_request FROM "${app_role}";
