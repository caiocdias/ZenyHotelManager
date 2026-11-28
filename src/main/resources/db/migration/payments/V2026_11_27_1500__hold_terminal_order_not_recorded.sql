-- Motivo novo da intenção Smart POS segura (M7 E18, rodada 1 da revisão da Task 3; ARCHITECTURE §12.2).
--
-- ORDER_NOT_RECORDED: a busca pela referência achou a order aprovada, mas o pedido START_TERMINAL_OPERATION não
-- consegue gravá-la (as tentativas se esgotaram com a marca de escrita em curso, e a conciliação só toma pedido
-- pendente). A venda existe no terminal e não confirma nada às cegas: a intenção fica segura para a conciliação (E05).
-- Só o CHECK muda; nenhuma linha é reescrita (as existentes têm held_reason nulo, MISMATCH ou UNKNOWN_STATE).
ALTER TABLE payments.terminal_operation
    DROP CONSTRAINT terminal_operation_held_ck,
    ADD CONSTRAINT terminal_operation_held_ck CHECK (
        held_reason IS NULL OR held_reason IN ('MISMATCH', 'UNKNOWN_STATE', 'ORDER_NOT_RECORDED'));
