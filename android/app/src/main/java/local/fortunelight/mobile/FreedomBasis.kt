package local.fortunelight.mobile

import android.content.Context
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.max

/** Estimated complete days are rounded separately, as in the desktop's two buckets. */
internal data class LightEstimate(val hours: Double, val before: Long, val after: Long,
                                  val assetsBefore: Long, val assetsAfter: Long)

/** A paired estimate. No local balance is authoritative and no history is downloaded. */
object FreedomBasis {
    private fun prefs(c: Context) = c.getSharedPreferences("light_estimate", Context.MODE_PRIVATE)
    private fun enabled(c: Context) = AppSettings(c).run { lightBasisEnabled && lightMode != LightMode.OFF }

    @Synchronized fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    @Synchronized fun update(context: Context, response: JSONObject) {
        val basis = response.optJSONObject("light_basis")
        if (basis == null || !enabled(context)) {
            clear(context)
            return
        }
        prefs(context).edit().putString("basis", basis.toString()).apply()
    }

    internal fun impact(context: Context, entry: LedgerEntry): LightEstimate? = runCatching {
        if (!enabled(context)) return null
        val raw = prefs(context).getString("basis", null) ?: return null
        // Only pending events which already qualified for feedback can change this estimate.
        // Exclude the current receipt. Confirmed movements on Windows are already in the basis.
        val pending = LedgerStore(context).use { ledger ->
            ledger.readableDatabase.rawQuery("""
                SELECT kind, SUM(amount_cents) FROM entries
                WHERE light_feedback_committed=1 AND state IN ('OBSERVED','READY')
                AND id<>? AND possible_duplicate_id IS NULL GROUP BY kind
            """.trimIndent(), arrayOf(entry.id)).use { cursor ->
                val totals = mutableMapOf<String, Double>()
                while (cursor.moveToNext()) totals[cursor.getString(0)] = cursor.getDouble(1)
                totals
            }
        }
        estimate(JSONObject(raw), entry.kind, entry.amountCents ?: return null,
            pending["INCOME"] ?: 0.0, (pending["EXPENSE"] ?: 0.0) - (pending["REFUND"] ?: 0.0),
            LocalDate.now(ZoneId.of("Asia/Shanghai")))
    }.getOrNull()

    internal fun estimate(b: JSONObject, kind: Kind, cents: Long, pendingIncome: Double,
                          pendingSpend: Double, today: LocalDate): LightEstimate? {
        if (cents <= 0 || kind !in setOf(Kind.INCOME, Kind.EXPENSE, Kind.REFUND)) return null
        val age = ChronoUnit.DAYS.between(LocalDate.parse(b.getString("as_of")), today)
        if (age !in 0L..30L) return null
        val base = b.getDouble("daily_cost_cents")
        val days = b.getInt("tracking_days")
        if (base <= 0.0 || days < 0) return null
        val horizon = days + if (b.getBoolean("rolling")) age else 0L
        val net = b.getDouble("net_days") * base + pendingIncome - pendingSpend
        val assets = b.getDouble("asset_days") * base
        val spending = base * days + pendingSpend
        val spendChange = when (kind) {
            Kind.EXPENSE -> cents.toDouble()
            Kind.REFUND -> -cents.toDouble()
            else -> 0.0
        }
        val costBefore = if (days == 0) base else spending / horizon
        val costAfter = if (days == 0) base else (spending + spendChange) / horizon
        if (costBefore <= 0 || costAfter <= 0) return null
        val newNet = if (kind == Kind.INCOME) net + cents else net - spendChange
        val before = (max(0.0, net) + assets) / costBefore
        val after = (max(0.0, newNet) + assets) / costAfter
        val hours = (after - before) * 24
        if (!hours.isFinite() || max(before, after) > 9e15 || assets < 0.0) return null
        // Reconstructing currency from the paired ratios can land one ULP below an integer.
        fun whole(days: Double) = Math.nextUp(days).toLong()
        val assetsBefore = whole(assets / costBefore)
        val assetsAfter = whole(assets / costAfter)
        return LightEstimate(hours, whole(max(0.0, net) / costBefore) + assetsBefore,
            whole(max(0.0, newNet) / costAfter) + assetsAfter, assetsBefore, assetsAfter)
    }
}
