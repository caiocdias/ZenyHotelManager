-- Cobrança Pix (M7 E02, D2 e D6 do plano; ARCHITECTURE §12.2).
--
-- payments.pix_charge guarda o "copia e cola" (o conteúdo do QR) que o provedor devolveu na criação da cobrança ou na
-- conciliação, gravado junto com o SENT do pedido. Um por intenção, append-only: o copia-e-cola não muda depois de
-- emitido. Só ASCII imprimível, até 512 caracteres (o mesmo formato que a porta confere; fora dele a resposta é
-- ambígua). Nunca vai a log nem trilha.
CREATE TABLE payments.pix_charge
(
    intent_id      UUID                     NOT NULL,
    copy_and_paste TEXT                     NOT NULL,
    created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT pix_charge_pk PRIMARY KEY (intent_id),
    CONSTRAINT pix_charge_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    -- O regex do PostgreSQL não repete mais de 255 vezes: o tamanho vai à parte.
    CONSTRAINT pix_charge_copy_and_paste_ck CHECK (
        char_length(copy_and_paste) <= 512 AND copy_and_paste ~ '^[\x20-\x7E]+$')
);

CREATE TRIGGER pix_charge_immutable
    BEFORE UPDATE OR DELETE
    ON payments.pix_charge
    FOR EACH ROW
EXECUTE FUNCTION payments.refuse_change();

-- O ALTER DEFAULT PRIVILEGES da pasta deu DML à tabela nova: append-only, só SELECT e INSERT.
REVOKE UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER ON TABLE payments.pix_charge FROM "${app_role}";

-- payments.pix_charge_check é a cadência da verificação da cobrança pela consulta ao provedor (o polling e o aviso do
-- webhook): quando verificar de novo (next_check_at), quantas verificações já houve (checks) e o instante do último
-- aviso ainda não atendido (requested_at, nulo sem aviso pendente). Mutável e sem dado do provedor. Nasce com a
-- cobrança, uma por intenção.
CREATE TABLE payments.pix_charge_check
(
    intent_id     UUID                     NOT NULL,
    next_check_at TIMESTAMP WITH TIME ZONE NOT NULL,
    checks        INTEGER                  NOT NULL,
    requested_at  TIMESTAMP WITH TIME ZONE,
    CONSTRAINT pix_charge_check_pk PRIMARY KEY (intent_id),
    CONSTRAINT pix_charge_check_intent_fk FOREIGN KEY (intent_id) REFERENCES payments.payment_intent (id),
    CONSTRAINT pix_charge_check_checks_ck CHECK (checks >= 0)
);

-- A seleção das verificações devidas, por próximo instante.
CREATE INDEX pix_charge_check_next_idx ON payments.pix_charge_check (next_check_at);
