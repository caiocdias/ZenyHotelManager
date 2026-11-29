-- Referência do prazo do expurgo dos dados sensíveis da FNRH (M8 E16, D-E16-1, Q-07): quando o `sensitive_data` ou a
-- `gender_description` passou a um valor novo. Anulável e sem CHECK: o perfil anterior à coluna usa `created_at` como
-- referência, e a imagem anterior da aplicação continua funcionando com o banco novo (ARCHITECTURE §11). A coluna é
-- gravada só pelo domínio (`Guest`) e zerada pela anonimização e pelo expurgo.

ALTER TABLE guests.guest
    ADD COLUMN sensitive_data_recorded_at TIMESTAMPTZ;
