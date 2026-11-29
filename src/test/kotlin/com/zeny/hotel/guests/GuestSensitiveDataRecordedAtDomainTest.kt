package com.zeny.hotel.guests

import com.zeny.hotel.guests.domain.Guest
import com.zeny.hotel.guests.domain.GuestProfile
import com.zeny.hotel.guests.domain.SensitiveGuestData
import com.zeny.hotel.shared.UserId
import com.zeny.hotel.shared.UuidV7
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * `sensitiveDataRecordedAt` (M8 E16, D-E16-1): a referência do prazo do expurgo muda só quando o dado sensível ou a
 * descrição do gênero passam a um valor novo; na mesclagem o sobrevivente leva o mais recente dos dois instantes só se
 * receber o dado do absorvido.
 */
class GuestSensitiveDataRecordedAtDomainTest {
    private val t0 = Instant.parse("2026-10-01T12:00:00Z")
    private val t1 = t0.plusSeconds(3_600)
    private val t2 = t0.plusSeconds(7_200)
    private val operator = UserId(UuidV7.generate())
    private val brown = SensitiveGuestData(RaceColor.BROWN, null)

    private fun profile(description: String? = null) =
        GuestProfile(
            "Maria da Silva",
            gender = if (description == null) Gender.FEMALE else Gender.OTHER,
            genderDescription = description,
        )

    @Test
    fun `a profile without sensitive data has no reference and the description sets it`() {
        Guest.create(profile(), t0).sensitiveDataRecordedAt.shouldBeNull()
        Guest.create(profile("Pessoa agênero"), t0).sensitiveDataRecordedAt shouldBe t0
    }

    @Test
    fun `recording a new value moves the reference and the same value or an empty one does not`() {
        val guest = Guest.create(profile(), t0)
        guest.recordSensitiveData(brown, t1)
        guest.sensitiveDataRecordedAt shouldBe t1

        guest.recordSensitiveData(brown, t2)
        guest.sensitiveDataRecordedAt shouldBe t1
        guest.recordSensitiveData(SensitiveGuestData(null, null), t2)
        guest.sensitiveDataRecordedAt shouldBe t1
    }

    @Test
    fun `resending the same description keeps the reference and a new one moves it`() {
        val guest = Guest.create(profile("Pessoa agênero"), t0)
        guest.update(profile("Pessoa agênero").copy(phone = "+55 11 98765-4321"), t1)
        guest.sensitiveDataRecordedAt shouldBe t0

        guest.update(profile("Outra descrição"), t2)
        guest.sensitiveDataRecordedAt shouldBe t2
    }

    @Test
    fun `anonymizing clears the reference`() {
        val guest = Guest.create(profile("Pessoa agênero"), t0)
        guest.anonymize(operator, t1)
        guest.sensitiveDataRecordedAt.shouldBeNull()
    }

    @Test
    fun `a merge takes the later reference only when the survivor receives the data`() {
        val takes = Guest.create(profile(), t0).apply { recordSensitiveData(brown, t0) }
        val source =
            Guest
                .create(
                    profile(),
                    t0,
                ).apply { recordSensitiveData(SensitiveGuestData(RaceColor.BLACK, null), t2) }
        takes.absorb(source, setOf(GuestMergeField.SENSITIVE_DATA), { _, _ -> true }, operator, t2.plusSeconds(1))
        takes.sensitiveDataRecordedAt shouldBe t2

        val keeps = Guest.create(profile(), t0).apply { recordSensitiveData(brown, t1) }
        val other =
            Guest
                .create(
                    profile(),
                    t0,
                ).apply { recordSensitiveData(SensitiveGuestData(RaceColor.BLACK, null), t2) }
        keeps.absorb(other, emptySet(), { _, _ -> true }, operator, t2.plusSeconds(1))
        keeps.sensitiveDataRecordedAt shouldBe t1

        val empty = Guest.create(profile(), t0)
        val full = Guest.create(profile(), t0).apply { recordSensitiveData(brown, t1) }
        empty.absorb(full, emptySet(), { _, _ -> true }, operator, t2)
        empty.sensitiveDataRecordedAt shouldBe t1
    }

    @Test
    fun `a merge that brings the description from the absorbed profile takes its reference`() {
        val survivor = Guest.create(profile().copy(gender = Gender.OTHER), t0)
        val absorbed = Guest.create(profile("Pessoa agênero"), t1)
        survivor.absorb(absorbed, emptySet(), { _, _ -> true }, operator, t2)

        survivor.genderDescription shouldBe "Pessoa agênero"
        survivor.sensitiveDataRecordedAt shouldBe t1
    }
}
