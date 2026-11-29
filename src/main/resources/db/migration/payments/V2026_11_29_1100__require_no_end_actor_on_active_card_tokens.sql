-- Coerência do token de cartão ativo (M7 E20, correção herdada da revisão da Task 1; ARCHITECTURE §8.3).
--
-- O ramo ACTIVE do card_token_coherence_ck passa a exigir também ended_by nulo: um token ativo não tem fim nem quem
-- o encerrou. Só o CHECK muda; nenhuma linha é reescrita (a aplicação só grava ended_by ao encerrar o token).
ALTER TABLE payments.card_token
    DROP CONSTRAINT card_token_coherence_ck,
    ADD CONSTRAINT card_token_coherence_ck CHECK (
        (status = 'ACTIVE' AND token_ciphertext IS NOT NULL AND holder_ciphertext IS NOT NULL AND ended_at IS NULL
            AND ended_by IS NULL)
            OR (status <> 'ACTIVE' AND token_ciphertext IS NULL AND holder_ciphertext IS NULL
            AND ended_at IS NOT NULL));
