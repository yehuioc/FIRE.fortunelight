package local.fortunelight.mobile

import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LedgerStoreTest {
    private lateinit var context: Context
    private lateinit var store: LedgerStore
    private val at = 1_800_000_000_000L
    private fun observation(event: String, time: Long = at, source: Source = Source.WECHAT, amount: Long = 1200L,
        kind: Kind = Kind.EXPENSE, evidence: String? = null, original: String? = null, reliable: Boolean = true) =
        Observation(source, time, amount, "合成测试商店", kind, reliable, event, evidence, original)

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("capture-outbox.db")
        store = LedgerStore(context)
    }
    @After fun cleanup() { store.close(); context.deleteDatabase("capture-outbox.db") }

    @Test fun explicitAlipayFundingInEitherOrderKeepsOnePaymentAndOneLight() {
        val wallet = CaptureRules.parseNotification("com.eg.android.AlipayGphone","交易提醒",
            "你有一笔321.45元的支出，领最高1.8元满5元提现。",at,"ali")!!
        val bank = CaptureRules.parseNotification("com.android.mms","工商银行",
            "尾号0000卡03月05日12:34支出(消费支付宝-测试商店)321.45元",at+2000,"card")!!
        for (bankFirst in listOf(true,false)) {
            store.close()
            context.deleteDatabase("capture-outbox.db")
            val pulses = mutableListOf<LedgerEntry>()
            store = LedgerStore(context) { pulses.add(it) }
            store.record(if (bankFirst) bank else wallet)
            store.settle(at+3000)
            if (bankFirst) assertTrue(store.pendingSync().isEmpty())
            store.close()
            store = LedgerStore(context) { pulses.add(it) }
            store.record(if (bankFirst) wallet else bank)
            assertFalse(store.record(bank))
            assertFalse(store.record(wallet))
            store.settle(at+4000,automaticOnly=true)
            assertEquals(32145L,pulses.single().amountCents)
            val payment = store.pendingSync().single()
            assertEquals(Source.ALIPAY,payment.source)
            assertEquals(32145L,payment.amountCents)
            val linked = store.list().single { it.state==LedgerState.FUNDING }
            assertEquals(payment.id,linked.possibleDuplicateId)
            assertFalse(store.review(linked.id,Kind.EXPENSE))
            store.markSynced(payment.id)
            store.settle(at+5000)
            assertTrue(store.pendingSync().isEmpty())
            store.separateFunding(payment.id)
            assertEquals(LedgerState.REVIEW,store.list().single { it.id==linked.id }.state)
            assertTrue(store.pendingSync().isEmpty())
        }
    }

    @Test fun explicitFundingOutsideWindowOrWithTwoMatchingOrdersRequiresReview() {
        for (ambiguous in listOf(false,true)) {
            store.close()
            context.deleteDatabase("capture-outbox.db")
            store = LedgerStore(context)
            store.record(observation("ali1",source=Source.ALIPAY,evidence="order-000001"))
            if (ambiguous) store.record(observation("ali2",source=Source.ALIPAY,evidence="order-000002"))
            store.record(observation("debit",time=at+(if (ambiguous) 10L else 120001L),
                source=Source.BANK,reliable=false).copy(fundingWallet=Source.ALIPAY))
            store.settle(at+150000)
            assertTrue(store.list().all { it.state==LedgerState.REVIEW })
            assertTrue(store.pendingSync().isEmpty())
        }
    }

    @Test fun cardOnlyOrUncertainChannelNeverAutoBooksOrMergesOnPriceAlone() {
        val debit = observation("debit",source=Source.BANK,reliable=false).copy(fundingWallet=Source.ALIPAY)
        store.record(debit)
        store.settle(at)
        assertEquals(LedgerState.REVIEW,store.list().single().state)
        store.record(observation("other",source=Source.WECHAT))
        store.settle(at)
        assertTrue(store.list().all { it.state==LedgerState.REVIEW })
        assertTrue(store.pendingSync().isEmpty())
    }

    @Test fun fastSyncLeavesAmbiguousPaymentsForReviewAndGuardsLateBankEcho() {
        store.record(observation("clear"))
        store.record(observation("unknown", amount = 4300L, reliable = false))
        store.record(observation("wallet", amount = 700L))
        store.record(observation("echo", amount = 700L, source = Source.BANK))
        store.settle(at - 1, automaticOnly = true)
        assertTrue(store.pendingSync().isEmpty())
        store.settle(at, automaticOnly = true)
        val entry = store.pendingSync().single()
        assertEquals(1200L, entry.amountCents)
        val sent = store.beginSync(entry.id)!!
        store.markSynced(entry.id, sent)
        store.record(observation("late", time = at + 20000, source = Source.BANK))
        store.settle(at + 30000, automaticOnly = true)
        assertTrue(store.pendingSync().isEmpty())
        assertEquals(LedgerState.OBSERVED, store.list().single { it.amountCents == 4300L }.state)
        store.settle(at + 30000)
        assertEquals(4, store.list().count { it.state == LedgerState.REVIEW })
    }

    @Test fun implementsCloseableOnAndroid28AndKeepsDurableData() {
        assertTrue((store as Any) is java.io.Closeable)
        store.record(observation("closeable"))
        store.close()
        LedgerStore(context).use { assertEquals(1, it.list().size) }
    }

    @Test fun unknownDeliveryReceiptStaysFrozenAcrossRestartUntilAcknowledgment() {
        val id = store.addManual(at, 1200, Kind.EXPENSE, "合成测试商店")
        val sent = store.beginSync(id)!!
        store.close(); store = LedgerStore(context)
        assertFalse(store.review(id, Kind.INCOME))
        assertFalse(store.ignore(id))
        assertEquals(id, store.pendingSync().single().id)
        assertEquals(sent, store.beginSync(id))
        store.markSynced(id, sent)
        assertEquals(LedgerState.SYNCED, store.list().single().state)
    }

    @Test fun permanentRejectionReleasesFreezeForUserRepair() {
        val id = store.addManual(at, 1200, Kind.EXPENSE, "合成测试商店")
        store.beginSync(id)
        store.markRejected(id, "invalid_entry")
        assertTrue(store.pendingSync().isEmpty())
        assertTrue(store.review(id, Kind.INCOME))
        assertEquals(Kind.INCOME, store.pendingSync().single().kind)
    }

    @Test fun lateBankReviewDuringUnknownDeliveryCanStillRetryAfterRestart() {
        store.record(observation("wallet")); store.settle(at)
        val original = store.pendingSync().single()
        store.beginSync(original.id)
        store.record(observation("bank", source = Source.BANK, time = at + 1000))
        store.close(); store = LedgerStore(context)
        val retry = store.pendingSync().single()
        assertEquals(original.id, retry.id)
        assertEquals(LedgerState.REVIEW, retry.state)
        val sent = store.beginSync(retry.id)!!
        store.markSynced(sent.id, sent)
        assertEquals(LedgerState.SYNCED, store.list().first { it.id == original.id }.state)
    }

    @Test fun acknowledgmentAfterLateBankCandidateMarksWalletSyncedAndKeepsBankReview() {
        store.record(observation("wallet"))
        store.settle(at)
        val sent = store.pendingSync().single()
        store.record(observation("bank", source = Source.BANK, time = at + 1000))
        assertEquals(LedgerState.REVIEW, store.list().first { it.id == sent.id }.state)
        store.markSynced(sent.id, sent)
        store.settle(at + 1000)
        assertEquals(LedgerState.SYNCED, store.list().first { it.id == sent.id }.state)
        assertEquals(LedgerState.REVIEW, store.list().first { it.source == Source.BANK }.state)
        assertEquals(sent.id, store.list().first { it.source == Source.BANK }.possibleDuplicateId)
    }

    @Test fun acknowledgedPayloadChangeIsVisibleAndNeverSilentlyMarkedSynced() {
        store.record(observation("wallet"))
        store.settle(at)
        val sent = store.pendingSync().single()
        assertTrue(store.review(sent.id, Kind.EXPENSE, amountCents = 1500))
        store.markSynced(sent.id, sent)
        val changed = store.list().single()
        assertEquals(LedgerState.ERROR, changed.state)
        assertEquals("entry_changed_after_send", changed.lastError)
        assertTrue(store.pendingSync().isEmpty())
    }

    @Test fun provenServerAcknowledgmentDoesNotHideConflictingPlatformEvidence() {
        store.record(observation("wallet", evidence = "same-platform-order"))
        store.settle(at)
        val sent = store.pendingSync().single()
        store.record(observation("conflicting-callback", amount = 1500, evidence = "same-platform-order"))
        store.markSynced(sent.id, sent)
        val changed = store.list().single()
        assertEquals(LedgerState.SYNCED, changed.state)
        assertEquals("synced_evidence_conflict", changed.lastError)
        assertEquals(sent.amountCents, changed.amountCents)
    }

    @Test fun survivesRestartAndRepeatedCallbackDoesNotDuplicate() {
        assertTrue(store.record(observation("callback")))
        assertFalse(store.record(observation("callback")))
        assertEquals(LedgerState.OBSERVED, store.list().single().state)
        store.close(); store = LedgerStore(context)
        assertFalse(store.record(observation("callback")))
        store.settle(at)
        assertEquals(LedgerState.READY, store.list().single().state)
        assertEquals(1, store.pendingSync().size)
    }

    @Test fun samePriceTwoTransactionsArePreservedAndCanBothBeConfirmed() {
        store.record(observation("first")); store.record(observation("second", at + 1000))
        store.settle(at + 2000)
        assertEquals(2, store.list().size)
        assertTrue(store.list().all { it.state == LedgerState.REVIEW })
        for (entry in store.list()) assertTrue(store.review(entry.id, Kind.EXPENSE))
        assertEquals(2, store.pendingSync().size)
        assertTrue(store.list().all { it.possibleDuplicateId == null })
    }

    @Test fun knownDifferentPlatformOrdersDoNotMakeSamePricePaymentsAmbiguous() {
        store.record(observation("screen1", evidence = "platform-order-one"))
        store.record(observation("screen2", at + 1000, evidence = "platform-order-two"))
        store.settle(at + 2000)
        assertEquals(2, store.pendingSync().size)
        assertTrue(store.list().all { it.possibleDuplicateId == null })
        assertFalse(store.record(observation("notification1", evidence = "platform-order-one")))
        assertEquals(2, store.list().size)
    }

    @Test fun bankBeforeWalletAndLateBankAfterWalletBothStayUnsentUntilConfirmed() {
        for (bankFirst in listOf(true, false)) {
            store.close(); context.deleteDatabase("capture-outbox.db"); store = LedgerStore(context)
            store.record(observation("first", source = if (bankFirst) Source.BANK else Source.WECHAT))
            store.record(observation("late", time = at + 6 * 60 * 60 * 1000L, source = if (bankFirst) Source.WECHAT else Source.BANK))
            store.settle(at + 7 * 60 * 60 * 1000L)
            assertTrue(store.pendingSync().isEmpty())
            assertEquals(2, store.list().size)
            val bank = store.list().single { it.source == Source.BANK }
            assertTrue(store.markDuplicate(bank.id))
            store.settle(at + 7 * 60 * 60 * 1000L)
            assertEquals(Source.WECHAT, store.pendingSync().single().source)
        }
    }

    @Test fun lateBankCannotDuplicateWalletAlreadyAcknowledged() {
        store.record(observation("wallet")); store.settle(at)
        val wallet = store.pendingSync().single(); store.markSynced(wallet.id)
        store.record(observation("bank", at + 10_000, Source.BANK)); store.settle(at + 10_000)
        assertTrue(store.pendingSync().isEmpty())
        assertEquals(LedgerState.SYNCED, store.list().single { it.id == wallet.id }.state)
        assertEquals(LedgerState.REVIEW, store.list().single { it.source == Source.BANK }.state)
    }

    @Test fun transferUncertainAndUnlinkedRefundAlwaysNeedReview() {
        store.record(observation("transfer", kind = Kind.TRANSFER))
        store.record(observation("unknown", kind = Kind.UNKNOWN, amount = 1300))
        store.record(observation("uncertain", amount = 1400, reliable = false))
        store.record(observation("refund", kind = Kind.REFUND, amount = 1500))
        store.settle(at)
        assertTrue(store.list().all { it.state == LedgerState.REVIEW })
        assertTrue(store.pendingSync().isEmpty())
        assertFalse(store.review(store.list().single { it.kind == Kind.REFUND }.id, Kind.REFUND))
    }

    @Test fun explicitRefundLinksToOriginalAndWaitsForItsAcknowledgement() {
        store.record(observation("purchase", amount = 2000, evidence = "original-platform-order"))
        store.record(observation("refund", at + 1000, amount = 500, kind = Kind.REFUND, evidence = "refund-platform-order", original = "original-platform-order"))
        store.settle(at + 2000)
        val original = store.list().single { it.kind == Kind.EXPENSE }
        val refund = store.list().single { it.kind == Kind.REFUND }
        assertEquals(original.id, refund.originalId)
        assertEquals(LedgerState.READY, refund.state)
        assertEquals(listOf(original.id), store.pendingSync().map { it.id })
        store.markSynced(original.id)
        assertEquals(listOf(refund.id), store.pendingSync().map { it.id })
        store.markRejected(refund.id, "refund_exceeds_expense")
        store.close(); store = LedgerStore(context)
        assertEquals(LedgerState.ERROR, store.list().single { it.id == refund.id }.state)
        assertTrue(store.pendingSync().isEmpty())
        assertTrue(store.review(refund.id, Kind.REFUND, original.id))
        assertEquals(refund.id, store.pendingSync().single().id)
    }

    @Test fun refundsCannotExceedOriginalOrUseIncomeAsOriginal() {
        val purchase = store.addManual(at, 2000, Kind.EXPENSE, "合成测试")
        store.addManual(at + 1, 1500, Kind.REFUND, "合成退款", purchase)
        store.record(observation("extra-refund", amount = 600, kind = Kind.REFUND))
        val refund = store.list().single { it.state == LedgerState.OBSERVED }
        assertFalse(store.review(refund.id, Kind.REFUND, purchase))
        val income = store.addManual(at, 1000, Kind.INCOME, "合成收入")
        assertFalse(store.review(refund.id, Kind.REFUND, income))
        assertFalse(store.ignore(purchase))
        assertFalse(store.review(purchase, Kind.INCOME))
        assertFalse(store.review(purchase, Kind.EXPENSE, amountCents = 1000))
    }

    @Test fun twoUnprovenRefundCallbacksCannotBothAutomaticallySubtract() {
        store.record(observation("purchase", amount = 5000, evidence = "original-platform-order"))
        store.record(observation("screen-refund", at + 1000, amount = 500, kind = Kind.REFUND, original = "original-platform-order"))
        store.record(observation("notice-refund", at + 2000, amount = 500, kind = Kind.REFUND, original = "original-platform-order"))
        store.settle(at + 3000)
        val original = store.list().single { it.kind == Kind.EXPENSE }
        store.markSynced(original.id)
        assertTrue(store.pendingSync().isEmpty())
        assertTrue(store.list().filter { it.kind == Kind.REFUND }.all { it.state == LedgerState.REVIEW })
    }

    @Test fun rawEvidenceAndSensitiveMerchantAreNotPersisted() {
        store.record(observation("raw-event-13800138000", evidence = "raw-order-123456789").copy(merchant = "账户6222021234567890"))
        assertEquals("微信支付", store.list().single().merchant)
        store.readableDatabase.rawQuery("SELECT evidence_id FROM entries", null).use {
            assertTrue(it.moveToFirst()); assertTrue(it.getString(0).matches(Regex("[a-f0-9]{64}")))
        }
        store.readableDatabase.rawQuery("SELECT event_key FROM events", null).use {
            assertTrue(it.moveToFirst()); assertTrue(it.getString(0).matches(Regex("[a-f0-9]{64}")))
        }
    }
}
