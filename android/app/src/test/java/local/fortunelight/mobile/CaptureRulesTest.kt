package local.fortunelight.mobile

import org.junit.Assert.*
import org.junit.Test

class CaptureRulesTest {
    private val at = 1_800_000_000_000L
    private fun wallet(text: String, title: String = "微信支付") = CaptureRules.parseNotification("com.tencent.mm", title, text, at, "event")
    private fun bank(text: String, title: String = "95555") = CaptureRules.parseNotification("com.android.mms", title, text, at, "event")

    @Test fun alipayTransactionReminderAndCardDebitExcludeOfferAndBalance() {
        fun ali(text: String, title: String = "交易提醒") = CaptureRules.parseNotification("com.eg.android.AlipayGphone",title,text,at,"ali")
        val msg = "你有一笔321.45元的支出，领最高1.8元满5元提现。"
        val receipt = ali(msg)!!
        assertEquals(32145L,receipt.amountCents)
        assertEquals(Kind.EXPENSE,receipt.kind)
        assertTrue(receipt.reliable)
        assertEquals(32145L,ali("你有一笔321.45元的支出")!!.amountCents)
        assertNull(ali(msg,"物流进度通知"))
        assertNull(wallet(msg,"交易提醒"))
        for (body in listOf("领最高1.8元满5元提现。","你有一笔321.45元的支出，已退款",
            "你有一笔321.45元的支出，另有1.8元的支出","你有一笔321.45元的支出待确认",
            "你有一笔321.4…","你有一笔0元的支出","你有一笔321.45元的收入","你有一笔321.45元的支出，验证码888888")) assertNull(body,ali(body))
        val card = "尾号0000卡03月05日12:34支出(消费支付宝-测试商店)"
        val debit = bank(card+"321.45元，余额12.00元。","工商银行")!!
        assertEquals(32145L,debit.amountCents)
        assertEquals("测试商店",debit.merchant)
        assertFalse(debit.reliable)
        assertEquals(Source.ALIPAY,debit.fundingWallet)
        assertNull(bank(card+"321.4…","工商银行"))
        assertNull(bank(card+"321.45元","联系人"))
        assertNull(bank("您预约的纪念币已通过核查，预约成功。","工商银行"))
    }

    @Test fun shortPaymentReceiptOnlyMatchesTrustedSinglePayment() {
        for (body in listOf("已支付¥12.00","已支付 ￥ 12.00","已付款12.00元","使用零钱支付\n¥12.00","已支付\u200b¥12.00")) {
            val result = wallet(body)!!
            assertEquals(1200L, result.amountCents)
            assertTrue(result.reliable)
            assertEquals(Kind.EXPENSE, result.kind)
            assertFalse(CaptureRules.unknownNotification("com.tencent.mm","微信支付",body))
        }
        for (text in listOf("未支付¥12.00","没有已支付¥12.00","已支付¥12.00，已退款","已支付¥12.00 余额¥20.00",
            "已支付¥12.00后可领券","已支付¥12.00\n已支付¥12.00","已支付¥0.00","已支付¥12.001","已支付1400","验证码 已支付¥12.00"))
            assertNull(text, wallet(text))
        assertNull(wallet("已支付¥12.00","同学"))
        assertNull(CaptureRules.parseScreen("com.tencent.mm",listOf("微信支付","使用零钱支付","¥12.00","账单详情"),at,"page"))
        assertEquals(235L, CaptureRules.parseNotification("com.eg.android.AlipayGphone","支付宝","已支付￥2.35",at,"a")?.amountCents)
    }

    @Test fun splitTitleIsReviewedAndVerifiedResultCanContainPayButton() {
        val item = wallet("付款金额：30.00元", "支付成功")!!
        assertFalse(item.reliable)
        assertEquals(3000L,item.amountCents)
        assertNull(wallet("付款金额：30.00元 验证码123456", "支付成功"))
        assertNull(wallet("付款金额：30.00元 待支付", "支付成功"))
        val result = CaptureRules.parseScreen("com.tencent.mm",listOf("支付成功","实付金额","30.00","扫码支付"),at,"page")
        assertEquals(3000L,result?.amountCents)
    }
    @Test fun successfulPaymentIsMinimalAndExactCents() {
        val result = wallet("支付成功，支付金额：￥12.30\n商户：测试便利店\n微信支付单号：420000123456789")!!
        assertEquals(1230L, result.amountCents)
        assertEquals("测试便利店", result.merchant)
        assertEquals(Kind.EXPENSE, result.kind)
        assertTrue(result.reliable)
        assertTrue(result.evidenceId!!.matches(Regex("[a-f0-9]{64}")))
        assertFalse(result.toString().contains("420000123456789"))
    }

    @Test fun chatAndFakeBankNotificationDoNotBecomePayments() {
        assertNull(wallet("支付成功 ￥12.30", "张三"))
        assertNull(CaptureRules.parseNotification("com.example.chat", "95555", "消费人民币12.30元", at, "event"))
        assertNull(bank("消费人民币12.30元", "朋友"))
        assertNull(CaptureRules.parseScreen("com.tencent.mm", listOf("张三：支付成功", "￥12.30", "商户：测试店"), at, "event"))
    }

    @Test fun onlySuccessScreenWithPaymentDetailsIsAccepted() {
        val result = CaptureRules.parseScreen("com.eg.android.AlipayGphone", listOf("支付成功", "￥", "28.90", "商家", "测试书店"), at, "screen")!!
        assertEquals(2890L, result.amountCents)
        assertTrue(result.reliable)
        assertNull(CaptureRules.parseScreen("com.tencent.mm", listOf("支付成功", "￥28.90"), at, "screen"))
    }

    @Test fun multipleAmountsNeedReviewAndNoGuessOfPaidAmount() {
        val result = wallet("支付成功 支付金额￥12.30 优惠前￥15.00")!!
        assertNull(result.amountCents)
        assertFalse(result.reliable)
    }

    @Test fun clearReceiptAndSalaryAreIncomeButGenericCreditIsNotGuessed() {
        assertEquals(Kind.INCOME, wallet("微信支付收款12.30元")!!.kind)
        assertTrue(wallet("收款成功 ￥12.30")!!.reliable)
        assertEquals(Kind.INCOME, bank("工资入账人民币1000.00元")!!.kind)
        assertNull(bank("转入人民币1000.00元"))
        assertNull(wallet("微信支付收款码，额度1000.00元"))
    }

    @Test fun amountFormattingAndDuplicateDisplayAreSafe() {
        assertEquals(123456L, wallet("支付成功 人民币1,234.56元")!!.amountCents)
        assertEquals(120L, wallet("支付成功 ￥1.20\n支付金额：1.20")!!.amountCents)
        assertNull(wallet("支付成功 ￥1.234"))
        assertNull(wallet("支付成功 ￥0.00"))
        assertNull(wallet("支付成功 -1.00元"))
        assertNull(wallet("支付成功后可获奖励100.00元"))
    }

    @Test fun bankTemplatesRejectBalanceVerificationAdsAndForecasts() {
        val rejected = listOf("账户余额人民币123.45元", "验证码123456，支出人民币100.00元", "本月消费金额人民币100.00元",
            "预计扣款人民币100.00元", "截至今日累计消费人民币100.00元", "限时抢消费券100.00元", "账单金额人民币100.00元", "欢迎办理贷款100000.00元")
        for (body in rejected) assertNull(body, bank(body))
        assertEquals(1230L, bank("您尾号1234的卡支出（支付宝）人民币12.30元【招商银行】")!!.amountCents)
        assertFalse(bank("您尾号1234的卡支出（支付宝）人民币12.30元【招商银行】")!!.reliable)
        assertFalse(bank("您尾号1234的卡消费人民币12.30元【招商银行】")!!.reliable)
        assertFalse(bank("您尾号1234的卡POS消费人民币12.30元【招商银行】")!!.reliable)
        assertTrue(bank("您尾号1234的卡POS刷卡消费人民币12.30元【招商银行】\n商户：合成便利店")!!.reliable)
        assertFalse(bank("消费人民币12.30元\n商户：POS眼镜店")!!.reliable)
        val ambiguous = bank("您的卡消费人民币12.30元，余额人民币100.00元")!!
        assertNull(ambiguous.amountCents)
        assertFalse(ambiguous.reliable)
    }

    @Test fun pendingFailureAndTransferNeverBecomeAutomaticExpense() {
        for (body in listOf("待支付 ￥12.30", "支付失败 ￥12.30", "退款申请 ￥12.30", "等待收款 ￥12.30")) assertNull(body, wallet(body))
        for (body in listOf("转账成功，支付金额￥12.30", "还款成功，支付金额￥12.30", "支付成功 商品：微信红包 ￥12.30")) {
            val result = wallet(body)!!
            assertEquals(Kind.TRANSFER, result.kind)
            assertFalse(result.reliable)
        }
        for (body in listOf("转账收入人民币100.00元", "转入收入人民币100.00元", "信用卡还款成功，收入人民币100.00元")) {
            val result = bank(body)!!
            assertEquals(Kind.TRANSFER, result.kind)
            assertFalse(result.reliable)
        }
    }

    @Test fun refundHasSeparateHashedOriginalEvidenceAndKeepsNoPrivateFields() {
        val original = wallet("支付成功 ￥20.00\n微信支付单号：420000123456789")!!
        val refund = wallet("退款到账 ￥10.00\n退款单号：420000987654321\n原交易单号：420000123456789\n商户：手机号13800138000")!!
        assertEquals(Kind.REFUND, refund.kind)
        assertEquals(original.evidenceId, refund.originalEvidenceId)
        assertNotEquals(refund.evidenceId, refund.originalEvidenceId)
        assertEquals("微信支付", refund.merchant)
        assertFalse(refund.toString().contains("13800138000"))
        assertNull(wallet("退款中 ￥10.00"))
        val ambiguousOrder = wallet("退款到账 ￥10.00\n微信支付单号：420000123456789")!!
        assertNull(ambiguousOrder.evidenceId) // a payment order field on a refund page is not a proven refund id
        assertNull(ambiguousOrder.originalEvidenceId)
    }
}
