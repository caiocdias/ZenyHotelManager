package com.zeny.hotel.reporting

import com.zeny.hotel.shared.Money
import com.zeny.hotel.shared.Percent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * O snapshot diário das estatísticas do hotel numa data operacional (M6 E23, D1). As contagens são **disjuntas** e
 * vêm das noites vendidas que hospedam (`sold` e não day use): [roomsSold] (plano `NORMAL`), [roomsComplimentary]
 * (`COURTESY`) e [roomsHouseUse] (`HOUSE_USE`). [roomsAvailable] é o total menos as UHs fora de ordem do inventário.
 * As receitas são dos lançamentos da data, sem repasse (a taxa de serviço) e sem impostos; [eventsRevenue] é zero até
 * o módulo de eventos. As derivadas: [occupancy] = ([roomsSold] + [roomsComplimentary]) ÷ [roomsAvailable] (2 casas),
 * [adr] = [roomRevenue] ÷ [roomsSold] e [revpar] = [roomRevenue] ÷ [roomsAvailable] (2 casas, `HALF_EVEN`); todas
 * `null` com denominador zero, e a ocupação também acima de 999,9999%.
 */
data class DailyStatisticsSnapshot(
    val businessDate: LocalDate,
    val roomsSold: Long,
    val roomsComplimentary: Long,
    val roomsHouseUse: Long,
    val roomsAvailable: Long,
    val roomsOutOfOrder: Long,
    val arrivals: Long,
    val departures: Long,
    val noShows: Long,
    val cancellations: Long,
    val roomRevenue: Money,
    val foodBeverageRevenue: Money,
    val eventsRevenue: Money,
    val otherRevenue: Money,
    val occupancy: Percent?,
    val adr: Money?,
    val revpar: Money?,
)

/** O tipo de um documento arquivado por data. Hoje só o PDF do fechamento; a lista pode crescer. */
enum class ArchivedReportKind {
    /** O PDF da data: o snapshot, o painel do dia e as pendências do fechamento. */
    DAY_REPORT,
}

/**
 * Um documento arquivado de uma data (`reporting.archived_report`): o [id] da linha é o dono do anexo no `files`, e o
 * [fileId] é o anexo sensível (PDF), baixado pelo `files` com a permissão `reporting.archive.read`.
 */
data class ArchivedReport(
    val id: UUID,
    val businessDate: LocalDate,
    val kind: ArchivedReportKind,
    val fileId: UUID,
    val createdAt: Instant,
)

/** O tipo de uma pendência da RF-FEC-04 que o fechamento do dia registra. */
enum class EndOfDayPendingKind {
    /** Conta aberta de reserva encerrada com saldo; a referência é o id da conta. */
    FOLIO_OPEN_BALANCE,

    /** Turno de caixa aberto; a referência é o id do turno. */
    CASHIER_SHIFT_OPEN,

    /**
     * Submissão à FNRH ainda não enviada com sucesso; a referência é o id da reserva. Com a integração desligada, é um
     * único item agrupado, de referência [EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE] (M8 E19).
     */
    FNRH_SUBMISSION_PENDING,

    /** Recebimento integrado (Pix) confirmado e ainda "a alocar" (M7 E15); a referência é o id do pedido. */
    RECEIPT_UNALLOCATED,

    /** Reembolso integrado (Pix) confirmado e ainda "a alocar" (M7 E17); a referência é o id do pedido. */
    REFUND_UNALLOCATED,
}

/**
 * Uma pendência da RF-FEC-04 para o fechamento registrar (M6 E13, D3): o [kind], a [reference] opaca (um id) e o
 * [detail], só com número, código e status (`"conta <número> da reserva <código>"`, `"caixa <número> aberto em
 * <data>"`, `"FNRH <operação> <status>"`, `"recebimento <forma> a alocar da conta <número>"`,
 * `"reembolso <forma> a alocar da conta <número>"`). Sem saldo, sem valor, sem nome de hóspede, sem nome do ponto de
 * caixa e sem a mensagem da última falha da FNRH (RN-13).
 */
data class EndOfDayPendingItem(
    val kind: EndOfDayPendingKind,
    val reference: UUID,
    val detail: String,
) {
    companion object {
        /**
         * A referência estável do item agrupado das submissões FNRH quando a integração não está configurada (M8 E19):
         * a mesma em todo fechamento, para a pendência não mudar de identidade entre os dias.
         */
        val FNRH_NOT_CONFIGURED_REFERENCE: UUID = UUID.fromString("00000000-0000-0000-0000-00000000e019")
    }
}

/**
 * A API pública do `reporting` (M6 E23). As operações não conferem permissão: quem chama (o fechamento do dia) já se
 * autorizou, como nas demais APIs entre módulos.
 */
interface ReportingApi {
    /**
     * O snapshot de [date]: grava `reporting.daily_statistics` na primeira chamada e devolve sempre o gravado, sem
     * recalcular. Roda na transação de quem chama (`REQUIRED`), em `READ COMMITTED`, de que a releitura depende;
     * chamadas simultâneas da mesma data gravam uma linha só
     * (`ON CONFLICT DO NOTHING` e releitura). Sem guarda de data no código: **só para a data que fecha ou anteriores**,
     * porque o snapshot de uma data cujo movimento ainda não terminou ficaria gravado incompleto; quem garante isso é
     * o fechamento do dia, que chama com a data que fecha.
     */
    fun snapshotDailyStatistics(date: LocalDate): DailyStatisticsSnapshot

    /**
     * Arquiva os documentos de [date] (hoje o PDF do fechamento, [ArchivedReportKind.DAY_REPORT]): para cada tipo, numa
     * **transação própria** (`REQUIRES_NEW`, que não vê o que a transação de quem chama ainda não gravou), toma uma
     * trava consultiva por (data, tipo) **antes** de conferir; se o tipo já está arquivado, devolve o gravado; senão
     * obtém o snapshot de [date] (cria se faltar), renderiza o PDF pelo `printing`, grava o anexo sensível pelo
     * `files` com o id da linha como dono e insere a linha do índice, tudo na mesma transação. Chamadas repetidas ou
     * simultâneas da mesma data dão um anexo e uma linha por tipo. A falha de render ou de gravação propaga e desfaz o
     * tipo (sem anexo órfão vinculado), para o fechamento ser retomado. O PDF traz o painel do dia e as pendências **no
     * momento do arquivo**; **só para a data que fecha** (como o snapshot). Não confere permissão.
     *
     * **O snapshot de [date] tem de estar confirmado (commit) antes da chamada**, em etapa ou transação anterior: o
     * arquivo abre `REQUIRES_NEW` e não vê o que a transação de quem chama ainda não gravou; com o snapshot pendente
     * lá, o `INSERT` da transação interna espera a chave única da externa e falha por `lock_timeout` (`55P03`) em
     * toda tentativa. Um segundo arquivo simultâneo da mesma data também pode falhar por `lock_timeout` (10 s) durante
     * um render longo; o motor do fechamento (E13) serializa as chamadas.
     */
    fun archiveDayReports(date: LocalDate): List<ArchivedReport>

    /**
     * As pendências da RF-FEC-04 **no estado corrente** (contas abertas de reservas encerradas com saldo, turnos de
     * caixa abertos, submissões à FNRH `PENDING`, `FAILED` e `INVALID`, recebimentos e reembolsos integrados
     * "a alocar"), um item por ocorrência, para o fechamento do dia registrá-las como pendência (M6 E13, D3). Lê o
     * mesmo que `GET /api/v1/reports/end-of-day-pending`, sem conferir permissão; roda na transação de quem chama.
     * Diferença para o relatório: com a integração da FNRH desligada (sem configuração completa), as submissões
     * `PENDING`, `FAILED` e `INVALID` viram um **único** item (referência
     * [EndOfDayPendingItem.FNRH_NOT_CONFIGURED_REFERENCE], detalhe só com a contagem total e por status), porque nada
     * será enviado e uma pendência por submissão só encheria o fechamento; com a integração ligada, segue um item por
     * submissão. O relatório HTTP continua listando cada submissão (M8 E19).
     */
    fun endOfDayPendingItems(): List<EndOfDayPendingItem>
}
