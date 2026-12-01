-- A divergência da aprovação achada pela consulta ao provedor da pré-autorização Smart POS (M7 E23, D9 do plano;
-- ARCHITECTURE §12.2; RN-03, RNF-10).
--
-- payments.card_authorization_report ganha source: CLIENT_REPORT nas linhas que já existem (o reporte do terminal TEF) e
-- PROVIDER na divergência que o servidor grava quando a consulta acha a order aprovada com a pré-autorização Smart POS
-- já vencida ou recusada. A linha PROVIDER nunca tem quem reportou (reported_by nulo) e não tem NSU (o Smart POS não o
-- tem); a CLIENT_REPORT segue exigindo o NSU aprovado e aceita o reported_by de antes. Uma divergência PROVIDER por
-- pré-autorização e tipo: a consulta repetida a reencontra e não grava outra. A tabela segue append-only.
--
-- Aditiva: nenhuma linha é reescrita (o DEFAULT é só o valor lido das linhas antigas) e os CHECKs de antes continuam
-- valendo para elas. Custo aceito do rollback: a versão anterior da api ignora a coluna source e o INSERT dela (sem
-- source) cai no DEFAULT CLIENT_REPORT, mas não lê uma linha PROVIDER como divergência da E05; como a api anterior não
-- cria pré-autorização Smart POS, só há linhas PROVIDER depois do uso do código desta etapa.
ALTER TABLE payments.card_authorization_report
    ADD COLUMN source VARCHAR(20) NOT NULL DEFAULT 'CLIENT_REPORT',
    ADD CONSTRAINT card_authorization_report_source_ck CHECK (source IN ('CLIENT_REPORT', 'PROVIDER')),
    -- A divergência da consulta nunca tem quem reportou nem NSU; o reported_by das linhas CLIENT_REPORT que já existem
    -- pode ser nulo (reporte sem usuário), então nada é exigido delas.
    ADD CONSTRAINT card_authorization_report_provider_ck CHECK (
        source = 'CLIENT_REPORT'
            OR (reported_by IS NULL AND nsu IS NULL AND kind = 'PRE_AUTHORIZATION'
            AND result = 'APPROVED' AND outcome = 'DISCREPANCY')),
    DROP CONSTRAINT card_authorization_report_coherence_ck,
    -- O reporte aprovado do cliente exige o NSU; a divergência PROVIDER aprovada não o tem.
    ADD CONSTRAINT card_authorization_report_coherence_ck CHECK (
        (result = 'APPROVED' AND (nsu IS NOT NULL OR source = 'PROVIDER') AND decline_code IS NULL
            AND outcome IN ('RECORDED', 'DISCREPANCY'))
            OR (result = 'DECLINED' AND outcome = 'DECLINED'));

-- Uma divergência PROVIDER por pré-autorização e tipo (a consulta repetida e a corrida terminam neste índice).
CREATE UNIQUE INDEX card_authorization_report_provider_uk
    ON payments.card_authorization_report (authorization_id, kind) WHERE source = 'PROVIDER';
