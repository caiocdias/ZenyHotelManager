-- O dono pré-autorização do pedido ao provedor (M7 E23, D4; ARCHITECTURE §12.2): a order de pré-autorização no
-- terminal Smart POS é pedida e cancelada por pedidos desta tabela, mas a pré-autorização não tem intenção (só a
-- captura vira pagamento, E19).
--
-- 1. card_authorization_id (FK para payments.card_authorization, anulável, fixa) é o novo dono; payment_intent_id passa
--    a anulável, e um CHECK exige exatamente um dos dois.
-- 2. As operações START_TERMINAL_AUTHORIZATION e CANCEL_TERMINAL_AUTHORIZATION exigem o dono pré-autorização; as quatro
--    antigas, a intenção (CHECK).
-- 3. Um pedido de cada operação nova por pré-autorização (índices únicos parciais).
-- 4. O gatilho das colunas fixas passa a incluir card_authorization_id.
--
-- Só alarga: a coluna nova nasce nula, o NOT NULL retirado e os CHECKs novos valem para as linhas que já existem (todas
-- com intenção e uma das quatro operações antigas); nenhuma linha é reescrita (produção).
-- Custo aceito do rollback: a versão anterior da api sobe com a migração aplicada (nada que ela lê some), mas lê
-- payment_intent_id como obrigatório e não conhece a coluna nova; as linhas com dono pré-autorização só passam a existir
-- com o código desta etapa, então voltar a api depois de haver uma delas exige antes removê-la do alcance dela.
ALTER TABLE payments.provider_request
    ADD COLUMN card_authorization_id UUID,
    ALTER COLUMN payment_intent_id DROP NOT NULL,
    ADD CONSTRAINT provider_request_authorization_fk FOREIGN KEY (card_authorization_id)
        REFERENCES payments.card_authorization (id),
    DROP CONSTRAINT provider_request_operation_ck,
    ADD CONSTRAINT provider_request_operation_ck CHECK (
        operation IN ('CREATE_PIX_CHARGE', 'REFUND', 'START_TERMINAL_OPERATION', 'CANCEL_TERMINAL_OPERATION',
                      'START_TERMINAL_AUTHORIZATION', 'CANCEL_TERMINAL_AUTHORIZATION')),
    ADD CONSTRAINT provider_request_owner_ck CHECK (num_nonnulls(payment_intent_id, card_authorization_id) = 1),
    ADD CONSTRAINT provider_request_owner_operation_ck CHECK (
        (operation IN ('START_TERMINAL_AUTHORIZATION', 'CANCEL_TERMINAL_AUTHORIZATION'))
            = (card_authorization_id IS NOT NULL));

-- Um pedido de cada operação nova por pré-autorização: o índice recusa o segundo, e o enfileiramento repetido devolve o
-- mesmo pedido.
CREATE UNIQUE INDEX provider_request_authorization_start_uk ON payments.provider_request (card_authorization_id)
    WHERE operation = 'START_TERMINAL_AUTHORIZATION';
CREATE UNIQUE INDEX provider_request_authorization_cancel_uk ON payments.provider_request (card_authorization_id)
    WHERE operation = 'CANCEL_TERMINAL_AUTHORIZATION';

-- As colunas fixas nunca mudam (agora também o dono pré-autorização), e só as transições da D1 do pedido.
CREATE OR REPLACE FUNCTION payments.check_provider_request_update() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.operation IS DISTINCT FROM OLD.operation
        OR NEW.provider IS DISTINCT FROM OLD.provider
        OR NEW.payment_intent_id IS DISTINCT FROM OLD.payment_intent_id
        OR NEW.card_authorization_id IS DISTINCT FROM OLD.card_authorization_id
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
