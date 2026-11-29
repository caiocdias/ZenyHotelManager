-- Captura da pré-autorização de cartão no TEF (M7 E19, ARCHITECTURE §12.2; RN-03, RNF-10).
--
-- A captura é uma intenção de pagamento TEF comum (o reporte, a idempotência, a expiração e o PaymentSucceeded da E03)
-- ligada à pré-autorização que ela captura por payment_intent.card_authorization_id. A coluna é nula em toda intenção
-- que não é captura, inclusive em todas as que já existem: ADD COLUMN nula e sem valor padrão não reescreve linha nem
-- passa pelo trigger de UPDATE, e a versão anterior da api, que não a conhece, continua gravando intenções sem ela.
-- A coluna entra nas colunas fixas da intenção: nasce com a intenção e nunca muda, nem pelo dono.
--
-- A transação de cartão da captura é gravada com kind CAPTURE: o par (terminal_id, nsu, kind) do índice único
-- card_transaction_terminal_nsu_uk separa a captura da venda. O CHECK é trocado (a tabela é append-only e já tem
-- linhas, todas SALE: a validação lê as linhas e não reescreve nenhuma).
ALTER TABLE payments.payment_intent
    ADD COLUMN card_authorization_id UUID,
    ADD CONSTRAINT payment_intent_card_authorization_fk FOREIGN KEY (card_authorization_id)
        REFERENCES payments.card_authorization (id);

-- A busca da captura mais recente de uma pré-autorização (e a FK).
CREATE INDEX payment_intent_card_authorization_idx ON payments.payment_intent (card_authorization_id, created_at, id)
    WHERE card_authorization_id IS NOT NULL;

-- Uma captura em curso ou feita por pré-autorização: a trava da pré-autorização no início da captura já enfileira duas
-- ao mesmo tempo; o índice repete a regra para qualquer escrita.
CREATE UNIQUE INDEX payment_intent_card_capture_open_uk ON payments.payment_intent (card_authorization_id)
    WHERE card_authorization_id IS NOT NULL AND status IN ('PENDING', 'SUCCEEDED');

CREATE OR REPLACE FUNCTION payments.check_payment_intent_fixed_columns() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.purpose IS DISTINCT FROM OLD.purpose
        OR NEW.target_type IS DISTINCT FROM OLD.target_type
        OR NEW.target_id IS DISTINCT FROM OLD.target_id
        OR NEW.amount IS DISTINCT FROM OLD.amount
        OR NEW.provider IS DISTINCT FROM OLD.provider
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR NEW.created_by IS DISTINCT FROM OLD.created_by
        OR NEW.expires_at IS DISTINCT FROM OLD.expires_at
        OR NEW.card_authorization_id IS DISTINCT FROM OLD.card_authorization_id THEN
        RAISE EXCEPTION 'Coluna fixa da intenção de pagamento (payments.payment_intent) não muda'
            USING ERRCODE = 'restrict_violation';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE payments.card_transaction
    DROP CONSTRAINT card_transaction_kind_ck,
    ADD CONSTRAINT card_transaction_kind_ck CHECK (kind IN ('SALE', 'CAPTURE'));
