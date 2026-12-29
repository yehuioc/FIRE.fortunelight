package local.fortunelight.mobile

import android.app.Application
import android.app.KeyguardManager
import android.os.PowerManager
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PhoneLightTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val at = 1_800_000_000_000L

    private fun paid(event: String, kind: Kind = Kind.EXPENSE, source: Source = Source.WECHAT,
        order: String? = event, cents: Long? = 2000L, reliable: Boolean = true) =
        Observation(source, at, cents, "合成测试商户", kind, reliable, event, order)

    @Test fun onlyFirstCommittedReliableRecordProducesFeedback() {
        val events = mutableListOf<LedgerEntry>()
        fun store() = LedgerStore(context) { event ->
            LedgerStore(context).use { assertTrue(it.list().contains(event)) }
            events += event
        }
        store().use {
            assertTrue(it.record(paid("order1")))
            assertFalse(it.record(paid("order1")))
            assertFalse(it.record(paid("other-channel", order = "order1")))
            assertTrue(it.record(paid("order2")))
            assertTrue(it.record(paid("unproven", source = Source.BANK)))
            assertTrue(it.record(paid("transfer", Kind.TRANSFER)))
            assertTrue(it.record(paid("unclear", Kind.INCOME, reliable = false)))
            assertEquals(listOf(Kind.EXPENSE, Kind.EXPENSE), events.map(LedgerEntry::kind))
            it.settle(at)
            assertEquals(2, events.size)
        }
        store().use {
            assertTrue(it.review(events[0].id, Kind.EXPENSE))
            val review = it.list().single { row -> row.kind == Kind.INCOME }
            assertTrue(it.review(review.id, Kind.INCOME))
            assertTrue(it.review(review.id, Kind.INCOME))
            assertEquals(listOf(Kind.EXPENSE, Kind.EXPENSE, Kind.INCOME), events.map(LedgerEntry::kind))
        }
    }

    @Test fun enrichmentAndManualRefundTriggerOnceWithoutPreviewOrTransferSideEffects() {
        val events = mutableListOf<LedgerEntry>()
        LedgerStore(context, events::add).use {
            assertTrue(it.record(paid("incomplete", kind = Kind.INCOME, cents = null, reliable = false)))
            assertFalse(it.record(paid("full", kind = Kind.INCOME, order = "incomplete")))
            assertFalse(it.record(paid("full-mirror", kind = Kind.INCOME, order = "incomplete")))
            val original = it.addManual(at, 2400, Kind.EXPENSE, "合成")
            it.addManual(at, 600, Kind.REFUND, "合成退款", original)
            it.addManual(at, 2600, Kind.TRANSFER, "合成转账")
            assertEquals(listOf(Kind.INCOME, Kind.EXPENSE, Kind.REFUND), events.map(LedgerEntry::kind))
        }
    }

    @Test fun capturedRefundNeedsVerifiableOriginalAndRemainingAmountBeforeItLights() {
        val events = mutableListOf<LedgerEntry>()
        LedgerStore(context, events::add).use { ledger ->
            assertTrue(ledger.record(paid("order", cents = 5_000)))
            assertTrue(ledger.record(paid("unlinked", Kind.REFUND, cents = 400)))
            assertTrue(ledger.record(paid("verified", Kind.REFUND, cents = 3_000).copy(originalEvidenceId = "order")))
            assertTrue(ledger.record(paid("excess", Kind.REFUND, cents = 2_500).copy(originalEvidenceId = "order")))
            assertEquals(listOf(5_000L, 3_000L), events.map(LedgerEntry::amountCents))
            assertEquals(events[0].id, events[1].originalId)

            ledger.settle(at)
            assertEquals(2, events.size)
            val unlinked = ledger.list().single { it.amountCents == 400L }
            assertTrue(ledger.review(unlinked.id, Kind.REFUND, originalId = events[0].id))
            assertEquals(listOf(Kind.EXPENSE, Kind.REFUND, Kind.REFUND), events.map(LedgerEntry::kind))
        }
    }

    @Test fun lockScreenAndDozeSuppressPresentation() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        val lock = shadowOf(context.getSystemService(KeyguardManager::class.java))
        power.setIsInteractive(true)
        lock.setKeyguardLocked(false)
        assertTrue(lightScreenAvailable(context))
        lock.setKeyguardLocked(true)
        assertFalse(lightScreenAvailable(context))
        lock.setKeyguardLocked(false)
        power.setIsInteractive(false)
        assertFalse(lightScreenAvailable(context))
    }

    @Test fun estimatesScaleWithoutInventingNumbersOrExposingMoney() {
        val fallback = LightPulse(false)
        assertFalse(fallback.detail.any(Char::isDigit))
        assertTrue(fallback.detail.contains("格数不代表天数"))
        val large = LightPulse(false, LightEstimate(-72.0, 10, 7, 0, 0))
        assertTrue(large.detail.contains("3 天"))
        assertFalse(large.detail.contains('¥'))
        assertTrue(LightPulse(true, preview = true).detail.contains("预览"))
    }

    @Test fun basisSyncRequiresOptInAndEnabledMode() {
        val settings = AppSettings(context)
        assertFalse(settings.lightBasisEnabled)
        assertFalse(CaptureHealth.payload(context, emptyList()).getBoolean("light_feedback"))
        settings.lightBasisEnabled = true
        assertTrue(CaptureHealth.payload(context, emptyList()).getBoolean("light_feedback"))
        settings.lightMode = LightMode.OFF
        assertFalse(CaptureHealth.payload(context, emptyList()).getBoolean("light_feedback"))
    }
}
