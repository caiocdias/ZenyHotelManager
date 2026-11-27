-- Divergência do aprovado tardio no cartão TEF (M7 E03, D3 do plano; ARCHITECTURE §12.2).
--
-- O terminal aprovou a venda depois de a intenção ter ficado final (EXPIRED, FAILED ou SUCCEEDED por outro NSU): a
-- transação fica gravada com outcome DISCREPANCY (V2026_11_27_1000) e a divergência CARD_APPROVED_AFTER_FINAL vai para
-- a mesma tabela das divergências de confirmação, com a transação em card_transaction_id, para a conciliação (E05). O
-- cartão não tem endToEndId: observed_end_to_end_id passa a ser anulável só nesse tipo, e card_transaction_id é
-- obrigatório nele e nulo nos outros (o mesmo desenho do refund_id da V2026_11_24_1200). A transação é sempre da própria
-- intenção (FK composta para a restrição única (id, intent_id) de payments.card_transaction).
--
-- As duas tabelas são append-only e confirmation_discrepancy já tem linhas: a coluna nova é nula e sem valor padrão
-- (nenhuma linha é reescrita nem passa pelo trigger de UPDATE), todas as linhas existentes têm um tipo antigo, com
-- observed_end_to_end_id preenchido e card_transaction_id nulo, então os CHECK e a FK valem para elas; a restrição única
-- nova de card_transaction só acrescenta um índice, sem tocar em linha.
ALTER TABLE payments.card_transaction
    ADD CONSTRAINT card_transaction_id_intent_uk UNIQUE (id, intent_id);

ALTER TABLE payments.confirmation_discrepancy
    ADD COLUMN card_transaction_id UUID;

ALTER TABLE payments.confirmation_discrepancy
    ALTER COLUMN observed_end_to_end_id DROP NOT NULL;

ALTER TABLE payments.confirmation_discrepancy
    DROP CONSTRAINT confirmation_discrepancy_kind_ck,
    ADD CONSTRAINT confirmation_discrepancy_kind_ck CHECK (kind IN
        ('AMOUNT_MISMATCH', 'PAID_AFTER_EXPIRY', 'PAID_AFTER_FAILURE', 'DIFFERENT_END_TO_END_ID',
         'DUPLICATE_END_TO_END_ID', 'REFUNDED_AFTER_FAILURE', 'NOT_DONE_AFTER_SUCCESS', 'CARD_APPROVED_AFTER_FINAL')),
    ADD CONSTRAINT confirmation_discrepancy_card_ck CHECK (
        (kind = 'CARD_APPROVED_AFTER_FINAL') = (card_transaction_id IS NOT NULL)),
    ADD CONSTRAINT confirmation_discrepancy_end_to_end_required_ck CHECK (
        kind = 'CARD_APPROVED_AFTER_FINAL' OR observed_end_to_end_id IS NOT NULL),
    ADD CONSTRAINT confirmation_discrepancy_card_fk FOREIGN KEY (card_transaction_id, intent_id)
        REFERENCES payments.card_transaction (id, intent_id);

-- Deduplicação: a divergência de cartão é uma por transação (o reporte repetido devolve a mesma e não grava outra).
CREATE UNIQUE INDEX confirmation_discrepancy_card_uk
    ON payments.confirmation_discrepancy (card_transaction_id)
    WHERE card_transaction_id IS NOT NULL;

-- A seleção do job payments-tef-expiry: as intenções TEF pendentes por validade.
CREATE INDEX payment_intent_tef_expiry_idx
    ON payments.payment_intent (expires_at)
    WHERE provider = 'TEF' AND status = 'PENDING';
