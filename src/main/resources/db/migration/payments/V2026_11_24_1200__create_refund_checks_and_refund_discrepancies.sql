-- Devolução Pix pela PaymentsApi (M7 E16, D3 e D4 do plano; ARCHITECTURE §12.2).
--
-- payments.refund_check é a cadência da verificação da devolução pela consulta ao provedor: quando verificar de novo
-- (next_check_at) e quantas verificações já houve (checks). Mutável e sem dado do provedor. Nasce com o pedido da
-- devolução pela PaymentsApi, uma por devolução (as devoluções anteriores, sem pedido, não têm).
CREATE TABLE payments.refund_check
(
    refund_id     UUID                     NOT NULL,
    next_check_at TIMESTAMP WITH TIME ZONE NOT NULL,
    checks        INTEGER                  NOT NULL,
    CONSTRAINT refund_check_pk PRIMARY KEY (refund_id),
    CONSTRAINT refund_check_refund_fk FOREIGN KEY (refund_id) REFERENCES payments.refund (id),
    CONSTRAINT refund_check_checks_ck CHECK (checks >= 0)
);

-- A seleção das verificações devidas, por próximo instante.
CREATE INDEX refund_check_next_idx ON payments.refund_check (next_check_at);

-- A divergência de uma devolução: a observação do provedor contrária a uma devolução já em estado final (devolvida
-- depois de recusada, ou não feita depois de confirmada) vai para a mesma tabela das divergências de confirmação, com
-- a devolução em refund_id (o valor observado é o da devolução e o endToEndId, o da intenção). refund_id é obrigatório
-- nos dois tipos novos e nulo nos antigos; a devolução é sempre da própria intenção (FK composta para a restrição única
-- (id, intent_id) de payments.refund, como no provider_request).
--
-- A tabela é append-only e já tem linhas: a coluna nova é nula e sem valor padrão (nenhuma linha é reescrita nem passa
-- pelo trigger de UPDATE), todas as linhas existentes têm um tipo antigo e ficam com refund_id nulo, então o CHECK e a
-- FK valem para elas.
ALTER TABLE payments.confirmation_discrepancy
    ADD COLUMN refund_id UUID;

ALTER TABLE payments.confirmation_discrepancy
    DROP CONSTRAINT confirmation_discrepancy_kind_ck,
    ADD CONSTRAINT confirmation_discrepancy_kind_ck CHECK (kind IN
        ('AMOUNT_MISMATCH', 'PAID_AFTER_EXPIRY', 'PAID_AFTER_FAILURE', 'DIFFERENT_END_TO_END_ID',
         'DUPLICATE_END_TO_END_ID', 'REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS')),
    ADD CONSTRAINT confirmation_discrepancy_refund_ck CHECK (
        (kind IN ('REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS')) = (refund_id IS NOT NULL)),
    ADD CONSTRAINT confirmation_discrepancy_refund_fk FOREIGN KEY (refund_id, intent_id)
        REFERENCES payments.refund (id, intent_id);

-- Deduplicação: a divergência de devolução é uma por devolução e tipo (duas devoluções da mesma intenção observam o
-- mesmo endToEndId e cada uma tem a sua); a de confirmação segue uma por intenção, tipo e pagamento, agora só nas
-- linhas sem devolução (todas as existentes, que já obedecem ao índice de V2026_11_23_1350).
DROP INDEX payments.confirmation_discrepancy_observation_uk;

CREATE UNIQUE INDEX confirmation_discrepancy_observation_uk
    ON payments.confirmation_discrepancy (intent_id, kind, observed_end_to_end_id)
    WHERE refund_id IS NULL;

CREATE UNIQUE INDEX confirmation_discrepancy_refund_uk
    ON payments.confirmation_discrepancy (refund_id, kind)
    WHERE refund_id IS NOT NULL;
