package local.fortunelight.mobile

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal data class DayMap(val asOf: String, val past: Int, val future: Int, val registered: Set<Int>,
    val assets: Long, val income: Long, val exact: Double, val cost: Double,
    val spent: Long, val earned: Long, val local: Int) {
    val lit = minOf(assets + income, future.toLong())
    val blue = minOf(assets, lit)
    val total = past + future
    val columns = minOf(total, kotlin.math.ceil(kotlin.math.sqrt(total * 16.0 / 9)).toInt()).coerceAtLeast(1)
    val edge = past + (lit.toInt() - 1).coerceAtLeast(0)
}

/** Desktop rows never enter the outbox. Bridge covers a committed upload whose
 * replacement desktop snapshot hasn't arrived (including process death). */
internal object Mirror {
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    fun create(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS mirror_state(data TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS mirror_rows(day TEXT, cents INTEGER, label TEXT, opening INTEGER)")
        db.execSQL("CREATE INDEX IF NOT EXISTS mirror_date ON mirror_rows(day)")
        db.execSQL("CREATE TABLE IF NOT EXISTS mirror_bridge(id TEXT PRIMARY KEY)")
    }
    private fun reset(db: SQLiteDatabase) {
        for (table in listOf("mirror_rows", "mirror_state", "mirror_bridge")) db.delete(table, null, null)
    }
    fun clear(db: SQLiteDatabase) {
        db.beginTransaction()
        try { reset(db); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }
    private fun state(db: SQLiteDatabase) = db.rawQuery("SELECT data FROM mirror_state", null).use {
        if (it.moveToFirst()) JSONObject(it.getString(0)) else null
    }
    fun revision(db: SQLiteDatabase) = state(db)?.getString("revision").orEmpty()
    fun accept(db: SQLiteDatabase, snapshot: JSONObject) {
        val rev = snapshot.getString("revision")
        require(rev.isNotBlank())
        if (!snapshot.has("rows")) {
            check(rev == revision(db))
            return
        }
        val rows = snapshot.getJSONArray("rows")
        val meta = JSONObject()
        for (k in listOf("revision", "as_of", "registered", "past", "future", "show_past", "manual", "assets", "override"))
            meta.put(k, snapshot.get(k))
        LocalDate.parse(meta.getString("as_of"))
        val days = meta.getJSONArray("registered")
        for (i in 0 until days.length()) LocalDate.parse(days.getString(i))
        for (k in listOf("past","future","override","assets")) require(meta.getLong(k) >= 0)
        require(meta.getLong("manual") >= -1L)
        db.beginTransaction()
        try {
            reset(db)
            db.execSQL("INSERT INTO mirror_state VALUES (?)", arrayOf(meta.toString()))
            db.compileStatement("INSERT INTO mirror_rows VALUES (?,?,?,?)").use { statement ->
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONArray(i)
                    statement.bindString(1, LocalDate.parse(row.getString(0)).toString())
                    statement.bindLong(2, row.getLong(1))
                    statement.bindString(3, row.getString(2))
                    statement.bindLong(4, if (row.getBoolean(3)) 1 else 0)
                    statement.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun page(db: SQLiteDatabase, offset: Int, limit: Int) = db.rawQuery(
        "SELECT day,cents,label FROM mirror_rows ORDER BY day DESC,rowid DESC LIMIT ? OFFSET ?",
        arrayOf(limit.toString(), offset.toString())).use { cursor ->
        buildList { while (cursor.moveToNext()) add(Triple(cursor.getString(0),cursor.getLong(1),cursor.getString(2))) }
    }

    // Keep acknowledged money visible until the next successful snapshot.
    private const val LOCAL = """SELECT date(COALESCE(o.occurred_at,e.occurred_at)/1000,'unixepoch','+8 hours') AS day,
        CASE WHEN e.kind='EXPENSE' THEN -e.amount_cents ELSE e.amount_cents END AS cents,
        e.kind='REFUND' AS refund,0 AS opening,1 AS local
        FROM entries e LEFT JOIN entries o ON e.original_id=o.id
        WHERE e.id!=? AND e.kind IN ('INCOME','EXPENSE','REFUND') AND
        ((e.light_feedback_committed=1 AND e.state IN ('OBSERVED','READY') AND e.possible_duplicate_id IS NULL)
          OR e.id IN (SELECT id FROM mirror_bridge))"""
    private const val TOTALS = """SELECT
        COALESCE(SUM(CASE WHEN cents>0 AND NOT refund THEN cents ELSE 0 END),0),
        COALESCE(SUM(CASE WHEN cents<0 OR refund THEN -cents ELSE 0 END),0),
        MIN(CASE WHEN NOT opening THEN day END),
        COALESCE(SUM(CASE WHEN day=? AND NOT opening AND (cents<0 OR refund) THEN -cents ELSE 0 END),0),
        COALESCE(SUM(CASE WHEN day=? AND NOT opening AND cents>0 AND NOT refund THEN cents ELSE 0 END),0),
        COALESCE(SUM(local),0)
        FROM (SELECT day,cents,0 AS refund,opening,0 AS local FROM mirror_rows UNION ALL $LOCAL)
        WHERE opening OR day<=?"""

    fun read(db: SQLiteDatabase, today: LocalDate = LocalDate.now(zone), exclude: String = ""): DayMap? {
        db.beginTransactionNonExclusive()
        try {
            val b = state(db) ?: return null
            val day = today.toString()
            return db.rawQuery(TOTALS, arrayOf(day, day, exclude, day)).use { c ->
                check(c.moveToFirst())
                val income = c.getLong(0)
                val spent = c.getLong(1)
                val first = c.getString(2)?.let(LocalDate::parse)
                val tracking = b.getInt("override").takeIf { it > 0 }?.toLong()
                    ?: first?.let { ChronoUnit.DAYS.between(it, today) + 1 } ?: 1L
                val manual = b.getLong("manual")
                val numerator = if (manual >= 0) manual else spent
                val divisor = if (manual >= 0) 1L else tracking
                val cost = numerator.toDouble() / divisor
                val net = (income - spent).coerceAtLeast(0)
                val assets = b.getLong("assets")
                fun whole(amount: Long) = if (numerator <= 0) 0L else
                    (BigInteger.valueOf(amount) * BigInteger.valueOf(divisor) / BigInteger.valueOf(numerator))
                        .min(BigInteger.valueOf(Long.MAX_VALUE / 2)).toLong()
                val asOf = b.getString("as_of")
                val age = ChronoUnit.DAYS.between(LocalDate.parse(asOf), today).toInt()
                val past = if (b.optBoolean("show_past", b.getInt("past") > 0)) (b.getInt("past")+age).coerceAtLeast(0) else 0
                val future = (b.getInt("future")-age).coerceAtLeast(0)
                val registered = b.getJSONArray("registered")
                val marks = buildSet {
                    for (i in 0 until registered.length()) {
                        val index = past - ChronoUnit.DAYS.between(LocalDate.parse(registered.getString(i)),today).toInt()
                        if (index in 0 until past) add(index)
                    }
                }
                DayMap(asOf, past, future, marks, whole(assets), whole(net),
                    if (cost > 0) (net.toDouble()+assets)/cost else 0.0, cost, c.getLong(3), c.getLong(4), c.getInt(5))
            }
        } finally { db.endTransaction() }
    }
    fun movement(db: SQLiteDatabase, id: String): LightEstimate? {
        db.beginTransactionNonExclusive()
        try {
            val today = LocalDate.now(zone)
            val before = read(db,today,id) ?: return null
            val after = read(db,today) ?: return null
            if (before.cost <= 0 || after.cost <= 0 || after.local == before.local) return null
            return LightEstimate((after.exact-before.exact)*24, before.lit, after.lit, before.blue, after.blue)
        } finally { db.endTransaction() }
    }
}
