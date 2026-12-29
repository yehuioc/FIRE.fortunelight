package local.fortunelight.mobile

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FreedomBasisTest {
    private val today = LocalDate.of(2026, 12, 13)
    private fun basis(days: Int) = JSONObject().put("as_of", today.toString())
        .put("tracking_days", days).put("daily_cost_cents", 10000)
        .put("net_days", 100.0).put("asset_days", 10.0).put("rolling", days > 0)

    @Test fun expenseChangesTheCostOfExistingTime() {
        val b = basis(10)
        val loss = FreedomBasis.estimate(b, Kind.EXPENSE, 10000, 0.0, 0.0, today)
        val gain = FreedomBasis.estimate(b, Kind.INCOME, 10000, 0.0, 0.0, today)
        assertEquals((109.0 / 1.1 - 110) * 24, loss!!.hours, 1e-7)
        assertEquals(110L, loss.before)
        assertEquals(99L, loss.after)
        assertEquals(9L, loss.assetsAfter)
        assertEquals(24.0, gain!!.hours, 1e-7)
        assertEquals(111L, gain.after)
        val back = FreedomBasis.estimate(b, Kind.REFUND, 10000, 0.0, 10000.0, today)
        assertEquals(-loss.hours, back!!.hours, 1e-7)
    }

    @Test fun countsTheBoundaryNotRoundedHours() {
        val loss = FreedomBasis.estimate(basis(0), Kind.EXPENSE, 2500, 0.0, 0.0, today)!!
        val partial = FreedomBasis.estimate(basis(0), Kind.EXPENSE, 2500, 5000.0, 0.0, today)!!
        assertEquals(loss.hours, partial.hours, 1e-7)
        assertEquals(1L, loss.before - loss.after)
        assertEquals(0L, partial.before - partial.after)
        val split = basis(0).put("asset_days", 10.75).put("net_days", 10.75)
        val separate = FreedomBasis.estimate(split, Kind.INCOME, 2500, 0.0, 0.0, today)!!
        assertEquals(20L, separate.before)
        assertEquals(21L, separate.after)
    }

    @Test fun partialTimeRollingDayAndMissingBasis() {
        assertEquals(-6.0, FreedomBasis.estimate(basis(0), Kind.EXPENSE, 2500, 0.0, 0.0, today)!!.hours, 1e-7)
        assertEquals(26.4, FreedomBasis.estimate(basis(10), Kind.INCOME, 10000, 0.0, 0.0, today.plusDays(1))!!.hours, 1e-7)
        assertNull(FreedomBasis.estimate(basis(1), Kind.REFUND, 10000, 0.0, 0.0, today))
        assertNull(FreedomBasis.estimate(basis(10), Kind.EXPENSE, 10000, 0.0, 0.0, today.plusDays(31)))
        assertNull(FreedomBasis.estimate(basis(10), Kind.TRANSFER, 10000, 0.0, 0.0, today))
    }
}
