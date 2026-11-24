-- A soma das devoluções em qualquer isolamento (M7 E01, correção do fim da etapa; substitui a função da
-- V2026_11_21_1000, que não é editada). O trigger refund_insert_checked continua o mesmo e passa a usar esta versão.
--
-- A trava consultiva enfileira as devoluções da mesma intenção, mas a soma só vê a devolução que acabou de ser
-- gravada se o comando tirar um retrato novo depois da espera. Em READ COMMITTED isso vale: cada comando do trigger lê
-- com um retrato próprio. Em REPEATABLE READ e SERIALIZABLE o retrato é o da transação, tirado antes da espera, e a
-- soma não vê a devolução da transação que segurava a trava: a segunda devolução passaria do valor confirmado. Uma
-- função PL/pgSQL não tem como ler fora do retrato da transação, então fora de READ COMMITTED a devolução é recusada
-- com falha de serialização (40001, que o cliente pode repetir), depois da trava: falha fechado, nunca acima do
-- confirmado. A aplicação pede devoluções sempre em READ COMMITTED (o padrão do banco e do Spring).
CREATE OR REPLACE FUNCTION payments.check_refund_insert() RETURNS trigger
    LANGUAGE plpgsql AS
$$
DECLARE
    confirmed payments.payment_intent%ROWTYPE;
    committed NUMERIC(14, 2);
BEGIN
    IF NEW.status <> 'REQUESTED' THEN
        RAISE EXCEPTION 'Devolução nasce pedida (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtext('payments.refund:' || NEW.intent_id::text));
    IF current_setting('transaction_isolation') <> 'read committed' THEN
        RAISE EXCEPTION 'Devolução só em READ COMMITTED: o retrato da transação não vê as devoluções concorrentes (payments.refund)'
            USING ERRCODE = 'serialization_failure';
    END IF;
    SELECT * INTO confirmed FROM payments.payment_intent WHERE id = NEW.intent_id;
    IF confirmed.status IS DISTINCT FROM 'SUCCEEDED' THEN
        RAISE EXCEPTION 'Devolução só de intenção confirmada (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT COALESCE(sum(amount), 0) INTO committed FROM payments.refund
    WHERE intent_id = NEW.intent_id AND status IN ('REQUESTED', 'SUCCEEDED');
    IF committed + NEW.amount > confirmed.amount THEN
        RAISE EXCEPTION 'Devoluções acima do valor confirmado (payments.refund)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;
