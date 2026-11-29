package com.zeny.hotel

import com.zeny.hotel.billing.BillingModule
import com.zeny.hotel.checklists.ChecklistsModule
import com.zeny.hotel.endofday.EndOfDayModule
import com.zeny.hotel.fnrh.FnrhModule
import com.zeny.hotel.frontdesk.FrontdeskModule
import com.zeny.hotel.guests.GuestsModule
import com.zeny.hotel.housekeeping.HousekeepingModule
import com.zeny.hotel.maintenance.MaintenanceModule
import com.zeny.hotel.notifications.NotificationsModule
import com.zeny.hotel.payments.PaymentsModule
import com.zeny.hotel.printing.PrintingModule
import com.zeny.hotel.rates.RatesModule
import com.zeny.hotel.reporting.ReportingModule
import com.zeny.hotel.reservations.ReservationsModule
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.modulith.ApplicationModule
import org.springframework.modulith.core.ApplicationModules
import org.springframework.modulith.docs.Documenter
import java.nio.file.Files
import java.nio.file.Path

/**
 * Verifica os limites entre módulos (ARCHITECTURE §3, §4 e §17): grafo acíclico e
 * acesso só à API pública (raiz do pacote) de outro módulo. Também gera a documentação
 * dos módulos em `build/spring-modulith-docs`.
 */
class ModularityTest {
    private val modules = ApplicationModules.of(ZenyHotelApplication::class.java)

    @Test
    fun `module structure is valid`() {
        modules.verify()
    }

    @Test
    fun `shared is declared as a shared module`() {
        val shared = modules.getModuleByName("shared")

        shared.isPresent shouldBe true
        shared.get().displayName shouldBe "Shared kernel"
        modules.sharedModules.map { it.identifier.toString() } shouldContain "shared"
    }

    @Test
    fun `iam depends only on shared`() {
        val iam = modules.getModuleByName("iam").orElseThrow()

        iam
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldBe
            listOf("shared")
    }

    @Test
    fun `hotel depends only on shared and files, and only on the public API of files`() {
        val hotel = modules.getModuleByName("hotel").orElseThrow()

        hotel
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            listOf("shared", "files")
        hotel
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.files.") }
            .filter { it.substringBeforeLast('.') != "com.zeny.hotel.files" }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `files depends only on shared`() {
        val files = modules.getModuleByName("files").orElseThrow()

        files
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldBe
            listOf("shared")
    }

    @Test
    fun `staff depends only on shared, iam and hotel, and only on their public APIs`() {
        val staff = modules.getModuleByName("staff").orElseThrow()

        staff
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            listOf("shared", "iam", "hotel")
        // Só a raiz de iam e hotel (a API pública); verify() barra os pacotes internos.
        val internalTypes =
            staff
                .getDirectDependencies(modules)
                .stream()
                .map { it.targetType.name }
                .filter { it.startsWith("com.zeny.hotel.iam.") || it.startsWith("com.zeny.hotel.hotel.") }
                .filter { it.substringBeforeLast('.').count { char -> char == '.' } > 3 }
                .toList()
        internalTypes shouldBe emptyList()
    }

    @Test
    fun `rooms depends only on shared and hotel, and only on their public APIs`() {
        val rooms = modules.getModuleByName("rooms").orElseThrow()
        val dependencies =
            rooms
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        dependencies shouldContain "shared"
        (dependencies - setOf("shared", "hotel")) shouldBe emptyList()
        // Só a raiz de hotel (a API pública); verify() barra os pacotes internos.
        rooms
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.hotel.") }
            .filter { it.substringBeforeLast('.') != "com.zeny.hotel.hotel" }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `checklists depends only on shared, hotel, staff and files, and only on their public APIs`() {
        val checklists = modules.getModuleByName("checklists").orElseThrow()
        val allowed = setOf("shared", "hotel", "staff", "files")
        val dependencies =
            checklists
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        // ARCHITECTURE §3.1: shared, hotel (data operacional e BusinessDateAdvanced), staff (escala do dia) e files
        // (fotos), exatamente (M2 E07).
        dependencies shouldContainExactlyInAnyOrder listOf("shared", "hotel", "staff", "files")
        (dependencies - allowed) shouldBe emptyList()
        // O módulo declara exatamente a lista da ARCHITECTURE: rooms, inventory e afins ficam barrados pelo verify().
        ChecklistsModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Nenhum tipo interno de outro módulo (só a raiz de cada um; verify() também barra).
        checklists
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.") && !it.startsWith("com.zeny.hotel.checklists.") }
            .filter { !it.startsWith("com.zeny.hotel.shared.") }
            .filter { it.substringBeforeLast('.').count { char -> char == '.' } > 3 }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `endofday depends only on its seven declared modules, and only on their public APIs`() {
        val endofday = modules.getModuleByName("endofday").orElseThrow()
        val allowed = setOf("shared", "hotel", "notifications", "reservations", "billing", "rooms", "reporting")
        val dependencies =
            endofday
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        // ARCHITECTURE §3.1: o módulo declara e usa exatamente shared, hotel, notifications, reservations, billing,
        // rooms e reporting (reservations, billing e rooms pelas etapas reais da M6 E11; reporting pelo snapshot, pelo
        // arquivo e pelas pendências da E13).
        dependencies.toSet() shouldBe allowed
        EndOfDayModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Nenhum tipo interno de outro módulo (só a raiz de cada um; verify() também barra).
        endofday
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.") && !it.startsWith("com.zeny.hotel.endofday.") }
            .filter { !it.startsWith("com.zeny.hotel.shared.") }
            .filter { it.substringBeforeLast('.').count { char -> char == '.' } > 3 }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `housekeeping depends only on shared, hotel, rooms, reservations, checklists, staff, notifications, billing`() {
        val housekeeping = modules.getModuleByName("housekeeping").orElseThrow()
        val allowed =
            setOf("shared", "hotel", "rooms", "reservations", "checklists", "staff", "notifications", "billing")
        val dependencies =
            housekeeping
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        // ARCHITECTURE §3.1 (camada Operação), M6 E01: shared, hotel (a data operacional das faxinas programadas,
        // pela HotelApi), rooms (os tipos de UH dos créditos e os locais das faxinas, pela RoomsApi) e checklists (o
        // vínculo ao modelo, pela ChecklistsApi); desde a E02, reservations (os eventos de saída e troca de UH e a
        // chegada prevista, pela ReservationsApi); desde a E03, staff (a escala das camareiras, pela StaffApi) e
        // notifications (o aviso da publicação do plano do dia, pela NotificationsApi); desde a E06, billing (a
        // cobrança do dano na conta da reserva, pela BillingApi), exatamente.
        dependencies.toSet() shouldBe allowed
        HousekeepingModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Nenhum tipo interno de outro módulo (só a raiz de cada um; verify() também barra).
        housekeeping
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.") && !it.startsWith("com.zeny.hotel.housekeeping.") }
            .filter { !it.startsWith("com.zeny.hotel.shared.") }
            .filter { it.substringBeforeLast('.').count { char -> char == '.' } > 3 }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `maintenance depends only on shared, hotel, rooms, staff, checklists, files, notifications`() {
        val maintenance = modules.getModuleByName("maintenance").orElseThrow()
        val allowed = setOf("shared", "hotel", "rooms", "staff", "checklists", "files", "notifications")
        val dependencies =
            maintenance
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        // ARCHITECTURE §3.1 (camada Operação), M6 E07 Tasks 1 e 2: shared, hotel (a data operacional do número legível,
        // pela HotelApi), rooms (a UH e a área da ordem, pela RoomsApi), staff (o responsável e o dono no escopo OWN,
        // pela StaffApi), files (os anexos, pela FilesApi) e notifications (o aviso da OS urgente, pela
        // NotificationsApi) e, na M6 E08, checklists (o evento ChecklistCompleted e os ids da raiz), exatamente. Sem
        // housekeeping nem inventory (M9).
        dependencies.toSet() shouldBe allowed
        MaintenanceModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Nenhum tipo interno de outro módulo (só a raiz de cada um; verify() também barra).
        maintenance
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.") && !it.startsWith("com.zeny.hotel.maintenance.") }
            .filter { !it.startsWith("com.zeny.hotel.shared.") }
            .filter { it.substringBeforeLast('.').count { char -> char == '.' } > 3 }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `reporting depends only on shared, hotel, printing, files`() {
        val reporting = modules.getModuleByName("reporting").orElseThrow()
        val allowed = setOf("shared", "hotel", "printing", "files")
        val dependencies =
            reporting
                .getDirectDependencies(modules)
                .uniqueModules()
                .map { it.identifier.toString() }
                .toList()

        // ARCHITECTURE §3.1 (camada Gestão), M6 E09: shared e hotel (a data operacional e o fuso, pela HotelApi). Os
        // dados dos outros módulos chegam só pelas views report_* (SQL), nunca por classe; printing (o PDF da data,
        // só a PrintingApi e os tipos dela) e files (o anexo sensível, só a FilesApi e os tipos dela) entram com a E23.
        dependencies.toSet() shouldBe allowed
        ReportingModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Só a raiz de hotel, printing e files (a API pública); verify() também barra os pacotes internos.
        reporting
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.hotel.") }
            .filter { it.substringBeforeLast('.') != "com.zeny.hotel.hotel" }
            .toList() shouldBe emptyList()
        listOf("printing", "files").forEach { module ->
            reporting
                .getDirectDependencies(modules)
                .stream()
                .map { it.targetType.name }
                .filter { it.startsWith("com.zeny.hotel.$module.") }
                .filter { it.substringBeforeLast('.') != "com.zeny.hotel.$module" }
                .toList() shouldBe emptyList()
        }
    }

    @Test
    fun `notifications depends only on shared and iam, and only on the public API of iam`() {
        val notifications = modules.getModuleByName("notifications").orElseThrow()
        val allowed = setOf("shared", "iam")

        // ARCHITECTURE §3.1 e H9 do M2: iam pela IamApi (destinatários por permissão e sessões ativas).
        notifications
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            listOf("shared", "iam")
        NotificationsModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Só a raiz de iam (a API pública); verify() também barra os pacotes internos.
        notifications
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.iam.") }
            .filter { it.substringBeforeLast('.') != "com.zeny.hotel.iam" }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `guests depends only on shared and files`() {
        val guests = modules.getModuleByName("guests").orElseThrow()

        // ARCHITECTURE §3.1 (camada Cadastros): files com os anexos do hóspede (E03 do M3), só pela FilesApi.
        guests
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            listOf("shared", "files")
        GuestsModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe setOf("shared", "files")
    }

    @Test
    fun `payments depends only on shared, notifications and hotel, by public APIs, never on billing`() {
        val payments = modules.getModuleByName("payments").orElseThrow()
        val allowed = setOf("shared", "notifications", "hotel")

        // ARCHITECTURE §3.1 (camada Financeiro), M3 E08 (H1): a intenção de pagamento neutra e os provedores. M7 E14:
        // notifications (o alerta de falha no envio ao provedor, pela NotificationsApi). M7 E20: hotel (Plataforma; o
        // fuso da validade do token de cartão, pela HotelApi). Nunca billing nem reservations: quem é dono do destino
        // escuta PaymentSucceeded, e o dono do token é opaco.
        payments
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder allowed.toList()
        PaymentsModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Só a raiz de notifications e hotel (a API pública); verify() também barra os internos.
        val publicApis = setOf("com.zeny.hotel.notifications", "com.zeny.hotel.hotel")
        payments
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { name -> publicApis.any { name.startsWith("$it.") } }
            .filter { it.substringBeforeLast('.') !in publicApis }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `billing depends only on shared, hotel, guests, notifications, payments and printing, by public APIs`() {
        val billing = modules.getModuleByName("billing").orElseThrow()
        val allowed = setOf("shared", "hotel", "guests", "notifications", "payments", "printing")

        // ARCHITECTURE §3.1 (camada Financeiro): hotel (data operacional) e guests (empresa dona ou pagadora), M3 E04;
        // notifications (a diferença no fechamento do turno de caixa, H14), M3 E07; payments (a intenção de pagamento
        // de todo recebimento e o PaymentSucceeded, H1), M3 E08;
        // printing (o extrato em PDF e ESC/POS, só a PrintingApi e os tipos dela), M5 E11. Nunca iam, reservas nem
        // fiscal.
        billing
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            allowed.toList()
        BillingModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        // Só a raiz de hotel, guests, notifications, payments e printing (a API pública); verify() também barra os
        // internos.
        val publicApis =
            setOf(
                "com.zeny.hotel.hotel",
                "com.zeny.hotel.guests",
                "com.zeny.hotel.notifications",
                "com.zeny.hotel.payments",
                "com.zeny.hotel.printing",
            )
        billing
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { name -> publicApis.any { name.startsWith("$it.") } }
            .filter { it.substringBeforeLast('.') !in publicApis }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `rates depends only on shared, hotel, rooms and billing, and only on their public APIs`() {
        val rates = modules.getModuleByName("rates").orElseThrow()
        val allowed = setOf("shared", "hotel", "rooms", "billing")

        // ARCHITECTURE §3.1 (camada Hospedagem), M4 E01: rooms (tipos de UH pela RoomsApi) e billing (códigos de
        // lançamento dos pacotes pela BillingApi); E02: hotel (faixas etárias de criança e data operacional pela
        // HotelApi). Nunca iam nem reservations.
        rates
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            allowed.toList()
        RatesModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        val publicApis = setOf("com.zeny.hotel.hotel", "com.zeny.hotel.rooms", "com.zeny.hotel.billing")
        rates
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { name -> publicApis.any { name.startsWith("$it.") } }
            .filter { it.substringBeforeLast('.') !in publicApis }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `reservations depends only on the allowed modules, by public APIs`() {
        val reservations = modules.getModuleByName("reservations").orElseThrow()
        val allowed =
            setOf("shared", "hotel", "rooms", "rates", "guests", "billing", "notifications", "printing", "payments")

        // ARCHITECTURE §3.1 (camada Hospedagem), M4 E05: hotel (data operacional pela HotelApi) e rooms (UHs ativas e
        // períodos OOO pela RoomsApi; os eventos RoomRegistryChanged e OutOfOrderChanged); E06: rates (vendabilidade,
        // preço, cotação e calendário de preços e restrições pela RatesApi); E07: guests (hóspedes pela GuestsApi, o
        // evento GuestsMerged e as portas de privacidade) e billing (a conta da reserva pela BillingApi); E10:
        // notifications (a notificação de realocação pela NotificationsApi, H11); M5 E11: printing (a confirmação em
        // PDF e na fila de impressão pela PrintingApi); M7 E20: payments (o token de cartão para garantia e a retenção
        // dele pela PaymentsApi, H16); nunca iam.
        reservations
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            allowed.toList()
        ReservationsModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        val publicApis =
            setOf(
                "com.zeny.hotel.hotel",
                "com.zeny.hotel.rooms",
                "com.zeny.hotel.rates",
                "com.zeny.hotel.guests",
                "com.zeny.hotel.billing",
                "com.zeny.hotel.notifications",
                "com.zeny.hotel.printing",
                "com.zeny.hotel.payments",
            )
        reservations
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { name -> publicApis.any { name.startsWith("$it.") } }
            .filter { it.substringBeforeLast('.') !in publicApis }
            .toList() shouldBe emptyList()
    }

    @Test
    fun `fnrh depends only on shared, guests, reservations, notifications and frontdesk`() {
        val fnrh = modules.getModuleByName("fnrh").orElseThrow()

        // M5 E07: a integração com a FNRH do Serpro fica na camada acima de Hospedagem (ARCHITECTURE §3.1). Nunca
        // iam nem tabela de outro schema; do `frontdesk`, só a porta dos rótulos (M6 E15); guests só pela API pública
        // (os dados do hóspede para a ficha).
        // M5 E08: reservations (os eventos de reserva e de hospedagem e a ReservationsApi, que dá o código da reserva)
        // e notifications (o alerta de falha no envio, pela NotificationsApi; Task 9).
        // M6 E15: frontdesk, só pela porta RegistrationCardLabels (teste abaixo).
        fnrh
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            listOf("shared", "guests", "reservations", "notifications", "frontdesk")
        FnrhModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe setOf("shared", "guests", "reservations", "notifications", "frontdesk")
    }

    @Test
    fun `fnrh uses only the registration card labels port from frontdesk`() {
        val fnrh = modules.getModuleByName("fnrh").orElseThrow()

        // M6 E15: a aresta fnrh -> frontdesk é só a porta; nenhum outro tipo do frontdesk (serviços, eventos, web).
        fnrh
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.frontdesk.") }
            .toList()
            .toSet() shouldBe setOf("com.zeny.hotel.frontdesk.RegistrationCardLabels")
    }

    @Test
    fun `printing depends only on shared, hotel and files`() {
        val printing = modules.getModuleByName("printing").orElseThrow()

        // M5 E10: agentes, impressoras e fila de impressão (ARCHITECTURE §3.1 e §14); nunca iam, notifications nem
        // tabela de outro schema. M5 E11: hotel (o perfil para o cabeçalho dos documentos) e files (o logotipo).
        printing
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder listOf("shared", "hotel", "files")
        PrintingModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe setOf("shared", "hotel", "files")
    }

    @Test
    fun `frontdesk depends only on the lower layers and staff, by APIs`() {
        val frontdesk = modules.getModuleByName("frontdesk").orElseThrow()
        val allowed =
            setOf(
                "shared",
                "hotel",
                "reservations",
                "rooms",
                "guests",
                "billing",
                "files",
                "rates",
                "staff",
                "printing",
            )

        // ARCHITECTURE §3.1 (camada Hospedagem), M5 E02: hotel (data operacional, fuso e política de early/late pela
        // HotelApi), reservations (a reserva, a alocação e as transições pela ReservationsApi), rooms (RN-05 e a
        // ocupação pela RoomsApi), guests (a identificação sem número e o alerta de restrição pela GuestsApi), billing
        // (a conta e a caução pela BillingApi) e files (o anexo da comprovação do menor pela FilesApi); M5 E03: rates,
        // só os tipos públicos que a ReservationsApi usa (o id do plano do walk-in e o tipo de garantia da política
        // copiada), nunca a RatesApi (as cobranças do check-out, desde a M6 E11, vêm pela regra do reservations);
        // M5 E06: staff, o setor e o responsável do recado, só pela StaffApi (e os tipos dela); M5 E11: printing, só a
        // PrintingApi (e os tipos dela), para os documentos e a impressão; nunca fnrh (camada
        // acima) nem iam.
        frontdesk
            .getDirectDependencies(modules)
            .uniqueModules()
            .map { it.identifier.toString() }
            .toList() shouldContainExactlyInAnyOrder
            allowed.toList()
        FrontdeskModule::class.java
            .getAnnotation(ApplicationModule::class.java)
            .allowedDependencies
            .toSet() shouldBe allowed
        val publicApis = (allowed - "shared").map { "com.zeny.hotel.$it" }.toSet()
        frontdesk
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { name -> publicApis.any { name.startsWith("$it.") } }
            .filter { it.substringBeforeLast('.') !in publicApis }
            .toList() shouldBe emptyList()
        frontdesk
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.rates.") }
            .toList()
            .toSet() shouldBe
            setOf(
                "com.zeny.hotel.rates.RatePlanId",
                "com.zeny.hotel.rates.GuaranteeType",
                // Desde a M6 E11 as cobranças do check-out vêm pela regra do reservations (NightCharge): sem PackageId
                // nem PackageCharge.
            )
        frontdesk
            .getDirectDependencies(modules)
            .stream()
            .map { it.targetType.name }
            .filter { it.startsWith("com.zeny.hotel.staff.") }
            .toList()
            .toSet() shouldBe
            setOf(
                // M5 E06: os recados leem o setor e o colaborador do responsável pela StaffApi.
                "com.zeny.hotel.staff.StaffApi",
                "com.zeny.hotel.staff.DepartmentId",
                "com.zeny.hotel.staff.DepartmentSummary",
                "com.zeny.hotel.staff.EmployeeSummary",
            )
    }

    @Test
    fun `no module other than staff and notifications depends on iam, only on the ports of shared`() {
        val dependents =
            modules
                .filter { it.identifier.toString() != "iam" }
                .filter { module ->
                    module.getDirectDependencies(modules).uniqueModules().anyMatch { it.identifier.toString() == "iam" }
                }.map { it.identifier.toString() }

        (dependents - setOf("staff", "notifications")) shouldBe emptyList()
    }

    @Test
    fun `writes module documentation`() {
        Documenter(modules).writeDocumentation()

        Files.exists(Path.of("build", "spring-modulith-docs", "components.puml")) shouldBe true
    }
}
