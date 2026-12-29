package local.fortunelight.mobile

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID
import kotlin.math.abs

/** A durable phone outbox; the PC remains the authoritative ledger. Raw evidence never enters SQLite. */
class LedgerStore(
    private val context: Context,
    private val onLightFeedback: ((LedgerEntry) -> Unit)? = null
) : SQLiteOpenHelper(context.applicationContext, "capture-outbox.db", null, 6), java.io.Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE entries (
            id TEXT PRIMARY KEY, occurred_at INTEGER NOT NULL, amount_cents INTEGER,
            merchant TEXT NOT NULL, source TEXT NOT NULL, kind TEXT NOT NULL, state TEXT NOT NULL,
            original_id TEXT, possible_duplicate_id TEXT, last_error TEXT,
            reliable INTEGER NOT NULL, user_confirmed INTEGER NOT NULL DEFAULT 0,
            evidence_id TEXT, original_evidence_id TEXT, captured_at INTEGER NOT NULL DEFAULT 0,
            order_hash TEXT, funding_wallet TEXT, light_feedback_committed INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("CREATE TABLE events (event_key TEXT PRIMARY KEY, entry_id TEXT NOT NULL)")
        db.execSQL("CREATE TABLE delivery_inflight (entry_id TEXT PRIMARY KEY)")
        db.execSQL("CREATE UNIQUE INDEX platform_evidence ON entries(source, evidence_id) WHERE evidence_id IS NOT NULL")
        db.execSQL("CREATE INDEX candidates ON entries(amount_cents, occurred_at)")
        createPendingLightIndex(db)
        Mirror.create(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 6) db.execSQL("ALTER TABLE entries ADD COLUMN funding_wallet TEXT")
        if (oldVersion < 5) Mirror.create(db)
        if (oldVersion < 2) db.execSQL("CREATE TABLE IF NOT EXISTS delivery_inflight (entry_id TEXT PRIMARY KEY)")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE entries ADD COLUMN captured_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE entries ADD COLUMN order_hash TEXT")
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE entries ADD COLUMN light_feedback_committed INTEGER NOT NULL DEFAULT 0")
            // Existing reliable pending rows affect estimates without replaying historical animations.
            db.execSQL("""UPDATE entries SET light_feedback_committed=1
                WHERE kind IN ('EXPENSE','INCOME','REFUND') AND (user_confirmed=1 OR
                (reliable=1 AND amount_cents>0 AND possible_duplicate_id IS NULL AND
                (state='READY' OR (state='OBSERVED' AND kind IN ('EXPENSE','INCOME')))))""")
            createPendingLightIndex(db)
        }
    }

    private fun createPendingLightIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS pending_light ON entries(kind,amount_cents) WHERE light_feedback_committed=1 AND state IN ('OBSERVED','READY')")
    }

    @Synchronized fun record(observation: Observation): Boolean {
        val saved = try { saveObservation(observation) } catch (error: android.database.sqlite.SQLiteException) {
            CaptureTrace.event(context, "本地数据库写入失败")
            throw error
        }
        if (CaptureTrace.active(context)) {
            val reason = when {
                !saved -> "相同事件或订单已处理，未新增"
                else -> {
                    val key = CaptureRules.digest("${observation.source}:${observation.eventId}")
                    val id = scalar(readableDatabase,"SELECT entry_id FROM events WHERE event_key=?",arrayOf(key))
                    val item = id?.let { row(readableDatabase,it) }
                    when {
                        item?.entry?.state == LedgerState.FUNDING -> "已关联支付记录，不另记支出"
                        item?.entry?.possibleDuplicateId != null -> "疑似重复，等待核对"
                        item?.feedbackCommitted == true -> "已保存，已触发灯阵反馈"
                        else -> "已保存，等待核对"
                    }
                }
            }
            CaptureTrace.event(context, "本机账本 · $reason")
        }
        return saved
    }

    private fun saveObservation(observation: Observation): Boolean = withLightFeedback { db, flash ->
        if (observation.eventId.isBlank() || observation.occurredAt <= 0) return@withLightFeedback false
        val eventKey = CaptureRules.digest("${observation.source}:${observation.eventId}")
        if (exists(db, "SELECT 1 FROM events WHERE event_key=?", arrayOf(eventKey))) return@withLightFeedback false
        val evidence = normalizeEvidence(observation.source, observation.evidenceId)
        val originalEvidence = normalizeEvidence(observation.source, observation.originalEvidenceId)
        val existingId = if (evidence == null) null else scalar(db,
            "SELECT id FROM entries WHERE source=? AND evidence_id=?",
            arrayOf(observation.source.name, evidence))
        if (existingId != null) {
            db.insertOrThrow("events", null, values("event_key" to eventKey, "entry_id" to existingId))
            // A fuller callback may enrich an unconfirmed observation with the same proven order id.
            val existing = row(db, existingId)!!
            if (!existing.confirmed && existing.entry.state !in setOf(LedgerState.SYNCED, LedgerState.IGNORED)) {
                if (existing.originalEvidence == null && originalEvidence != null) {
                    db.update("entries", values("original_evidence_id" to originalEvidence), "id=?", arrayOf(existingId))
                }
                val amount = observation.amountCents?.takeIf { it in 1..99_999_999_999L }
                if (existing.entry.kind != observation.kind) {
                    db.update("entries", values("reliable" to 0, "state" to LedgerState.REVIEW.name,
                        "last_error" to "同一交易标识的类型冲突，请确认"), "id=?", arrayOf(existingId))
                } else if (existing.entry.amountCents != null && amount != null && existing.entry.amountCents != amount) {
                    db.update("entries", values("reliable" to 0, "state" to LedgerState.REVIEW.name,
                        "last_error" to "同一交易标识的金额冲突，请确认"), "id=?", arrayOf(existingId))
                } else if (amount != null && observation.reliable && existing.entry.amountCents == null) {
                    db.update("entries", values("amount_cents" to amount, "reliable" to 1,
                        "merchant" to CaptureRules.safeMerchant(observation.merchant, observation.source)), "id=?", arrayOf(existingId))
                    linkCandidates(db, existingId)
                    flash(existingId)
                } else if (existing.entry.kind == Kind.REFUND && existing.originalEvidence == null && originalEvidence != null) {
                    flash(existingId)
                }
            }
            return@withLightFeedback false
        }
        val id = UUID.randomUUID().toString()
        val amount = observation.amountCents?.takeIf { it in 1..99_999_999_999L }
        db.insertOrThrow("entries", null, values("id" to id, "occurred_at" to observation.occurredAt,
            "amount_cents" to amount, "merchant" to CaptureRules.safeMerchant(observation.merchant, observation.source),
            "source" to observation.source.name, "kind" to observation.kind.name,
            "state" to (if (observation.needsReview) LedgerState.REVIEW else LedgerState.OBSERVED).name, "reliable" to if (observation.reliable && amount != null) 1 else 0,
            "evidence_id" to evidence, "original_evidence_id" to originalEvidence,
            "captured_at" to System.currentTimeMillis(), "order_hash" to observation.orderHash,
            "funding_wallet" to observation.fundingWallet?.name))
        db.insertOrThrow("events", null, values("event_key" to eventKey, "entry_id" to id))
        linkCandidates(db, id)
        if (observation.reliable && amount != null) flash(id)
        true
    }

    /** Called by the daily reminder, not by every screen callback. */
    @Synchronized fun settle(now: Long, automaticOnly: Boolean = false) = transaction { db ->
        val rows = rows(db).filter { it.entry.state in setOf(LedgerState.OBSERVED, LedgerState.REVIEW) && it.entry.occurredAt <= now }
            .sortedBy { if (it.entry.kind == Kind.REFUND) 1 else 0 }
        for (r in rows) {
            if (r.confirmed) continue
            var originalId = r.entry.originalId
            if (r.entry.kind == Kind.REFUND && originalId == null && r.originalEvidence != null) {
                originalId = scalar(db, "SELECT id FROM entries WHERE source=? AND kind='EXPENSE' AND evidence_id=? AND state!='IGNORED'",
                    arrayOf(r.entry.source.name, r.originalEvidence))
            }
            val clear = r.reliable && r.entry.amountCents != null && r.entry.possibleDuplicateId == null && when (r.entry.kind) {
                Kind.EXPENSE, Kind.INCOME -> true
                Kind.REFUND -> validRefund(db, r.entry.id, originalId, r.entry.amountCents)
                else -> false
            }
            if (automaticOnly && (!clear || r.entry.state != LedgerState.OBSERVED)) continue
            db.update("entries", values("state" to if (clear) LedgerState.READY.name else LedgerState.REVIEW.name,
                "original_id" to originalId), "id=?", arrayOf(r.entry.id))
        }
    }

    @Synchronized fun list(): List<LedgerEntry> = rows(readableDatabase).map { it.entry }

    /** Confirmation means this is a real distinct transaction. Duplicate suppression is a separate explicit action. */
    @Synchronized fun review(id: String, kind: Kind, originalId: String? = null, amountCents: Long? = null, merchant: String? = null): Boolean = withLightFeedback { db, flash ->
        if (isInFlight(db, id)) return@withLightFeedback false
        val r = row(db, id) ?: return@withLightFeedback false
        if (r.entry.state in setOf(LedgerState.SYNCED, LedgerState.IGNORED, LedgerState.FUNDING)) return@withLightFeedback false
        val amount = amountCents ?: r.entry.amountCents
        if (amount == null || amount !in 1..99_999_999_999L) return@withLightFeedback false
        val children = rows(db).filter { it.entry.originalId == id && it.entry.state != LedgerState.IGNORED }
        if (children.isNotEmpty() && kind != Kind.EXPENSE) return@withLightFeedback false
        val reservedRefund = children.filter { it.entry.state in setOf(LedgerState.READY, LedgerState.SYNCED, LedgerState.ERROR) }
            .sumOf { it.entry.amountCents ?: 0L }
        if (reservedRefund > amount) return@withLightFeedback false
        val original = if (kind == Kind.REFUND) originalId ?: r.entry.originalId else null
        if (kind == Kind.REFUND && !validRefund(db, id, original, amount)) return@withLightFeedback false
        val ready = kind in setOf(Kind.EXPENSE, Kind.INCOME, Kind.REFUND)
        val updated = db.update("entries", values("kind" to kind.name, "amount_cents" to amount,
            "merchant" to CaptureRules.safeMerchant(merchant ?: r.entry.merchant, r.entry.source),
            "original_id" to original, "possible_duplicate_id" to null, "last_error" to null,
            "user_confirmed" to 1, "state" to if (ready) LedgerState.READY.name else LedgerState.REVIEW.name), "id=?", arrayOf(id)) > 0
        if (updated && (kind != r.entry.kind || amount != r.entry.amountCents)) releaseFunding(db,id)
        if (updated && ready && !r.feedbackCommitted) flash(id)
        updated
    }

    @Synchronized fun addManual(occurredAt: Long, amountCents: Long, kind: Kind, merchant: String, originalId: String? = null): String = withLightFeedback { db, flash ->
        require(occurredAt > 0 && amountCents in 1..99_999_999_999L) { "时间与金额必须有效" }
        val id = UUID.randomUUID().toString()
        require(kind != Kind.REFUND || validRefund(db, id, originalId, amountCents)) { "退款必须选择有效原消费，且不能超过未退金额" }
        db.insertOrThrow("entries", null, values("id" to id, "occurred_at" to occurredAt, "amount_cents" to amountCents,
            "merchant" to CaptureRules.safeMerchant(merchant, Source.MANUAL), "source" to Source.MANUAL.name,
            "kind" to kind.name, "state" to if (kind in setOf(Kind.EXPENSE, Kind.INCOME, Kind.REFUND)) LedgerState.READY.name else LedgerState.REVIEW.name,
            "original_id" to if (kind == Kind.REFUND) originalId else null, "reliable" to 1, "user_confirmed" to 1,
            "captured_at" to System.currentTimeMillis()))
        flash(id)
        id
    }

    /** A refund is not sent until its original has been acknowledged by the authoritative PC ledger. */
    @Synchronized fun pendingSync(): List<LedgerEntry> {
        val all = rows(readableDatabase).map { it.entry }
        val synced = all.filter { it.state == LedgerState.SYNCED }.map { it.id }.toSet()
        return all.filter { (it.state == LedgerState.READY || isInFlight(readableDatabase, it.id)) && it.kind in setOf(Kind.EXPENSE, Kind.INCOME, Kind.REFUND) &&
            (it.kind != Kind.REFUND || it.originalId in synced) }
            .sortedWith(compareBy<LedgerEntry> { if (it.kind == Kind.REFUND) 1 else 0 }.thenBy { it.occurredAt })
    }

    /** Durable freeze before the first network byte. A lost reply must be retried, not edited away. */
    @Synchronized fun beginSync(id: String): LedgerEntry? = transaction { db ->
        val item = row(db, id)?.entry ?: return@transaction null
        if (item.state != LedgerState.READY && !isInFlight(db, id)) return@transaction null
        if (item.kind !in setOf(Kind.EXPENSE, Kind.INCOME, Kind.REFUND)) return@transaction null
        if (item.kind == Kind.REFUND && item.originalId?.let { row(db, it)?.entry?.state } != LedgerState.SYNCED) return@transaction null
        db.insertWithOnConflict("delivery_inflight", null, values("entry_id" to id), SQLiteDatabase.CONFLICT_IGNORE)
        item.copy(state = LedgerState.READY)
    }

    @Synchronized fun markSynced(id: String, acknowledged: LedgerEntry? = null): Unit = transaction { db ->
        val stored = row(db, id) ?: return@transaction
        val current = stored.entry
        if (acknowledged == null && current.state !in setOf(LedgerState.READY, LedgerState.ERROR)) return@transaction
        if (acknowledged != null) {
            require(acknowledged.id == id && acknowledged.state == LedgerState.READY)
            val same = current.occurredAt == acknowledged.occurredAt && current.amountCents == acknowledged.amountCents &&
                current.merchant == acknowledged.merchant && current.source == acknowledged.source &&
                current.kind == acknowledged.kind && current.originalId == acknowledged.originalId && current.state != LedgerState.IGNORED
            if (!same) {
                db.update("entries", values("state" to LedgerState.ERROR.name, "last_error" to "entry_changed_after_send"), "id=?", arrayOf(id))
                db.delete("delivery_inflight", "entry_id=?", arrayOf(id))
                return@transaction
            }
        }
        // A bank candidate can arrive while HTTPS is in flight. The acknowledged wallet row is
        // still booked; the new bank candidate remains available for the user's duplicate decision.
        db.execSQL("INSERT OR IGNORE INTO mirror_bridge SELECT ? WHERE EXISTS (SELECT 1 FROM mirror_state)", arrayOf(id))
        val warning = if (current.state == LedgerState.REVIEW && (current.lastError != null || !stored.reliable)) "synced_evidence_conflict" else null
        db.update("entries", values("state" to LedgerState.SYNCED.name, "last_error" to warning), "id=?", arrayOf(id))
        db.delete("delivery_inflight", "entry_id=?", arrayOf(id))
        Unit
    }

    @Synchronized fun markRejected(id: String, reason: String): Unit = transaction { db ->
        // Persist a local error code/short message; never store response bodies or account data.
        val safeReason = if (Regex("^[A-Za-z0-9_ .:()/-]{1,100}$").matches(reason) && !Regex("[0-9]{6,}|https?://").containsMatchIn(reason)) reason else "同步未完成，请检查连接或确认记录"
        db.update("entries", values("state" to LedgerState.ERROR.name, "last_error" to safeReason),
            "id=? AND state IN ('OBSERVED','REVIEW','READY','ERROR')", arrayOf(id))
        db.delete("delivery_inflight", "entry_id=?", arrayOf(id))
        Unit
    }

    @Synchronized fun ignore(id: String): Boolean = transaction { db ->
        if (isInFlight(db, id)) return@transaction false
        val r = row(db, id) ?: return@transaction false
        if (r.entry.state == LedgerState.SYNCED) return@transaction false
        // A queued refund cannot outlive an ignored original. Keep the original until refunds are resolved.
        if (exists(db, "SELECT 1 FROM entries WHERE original_id=? AND state!='IGNORED'", arrayOf(id))) return@transaction false
        val changed = db.update("entries", values("state" to LedgerState.IGNORED.name, "user_confirmed" to 1, "last_error" to null), "id=?", arrayOf(id)) > 0
        refreshLinksAfterIgnore(db, id)
        changed
    }

    @Synchronized fun markDuplicate(id: String): Boolean = transaction { db ->
        if (isInFlight(db, id)) return@transaction false
        val r = row(db, id) ?: return@transaction false
        val other = r.entry.possibleDuplicateId?.let { row(db, it) } ?: return@transaction false
        if (r.entry.state == LedgerState.SYNCED || other.entry.state == LedgerState.IGNORED) return@transaction false
        if (exists(db, "SELECT 1 FROM entries WHERE original_id=? AND state!='IGNORED'", arrayOf(id))) return@transaction false
        val changed = db.update("entries", values("state" to LedgerState.IGNORED.name, "user_confirmed" to 1, "last_error" to null), "id=?", arrayOf(id)) > 0
        refreshLinksAfterIgnore(db, id)
        changed
    }

    private fun releaseFunding(db: SQLiteDatabase, walletId: String) {
        db.update("entries", values("state" to LedgerState.REVIEW.name, "possible_duplicate_id" to null,
            "funding_wallet" to null), "state='FUNDING' AND possible_duplicate_id=?", arrayOf(walletId))
    }

    @Synchronized fun separateFunding(walletId: String) = transaction { db -> releaseFunding(db,walletId) }

    private fun refreshLinksAfterIgnore(db: SQLiteDatabase, ignoredId: String) {
        releaseFunding(db,ignoredId)
        val affected = rows(db).filter { it.entry.possibleDuplicateId == ignoredId && it.entry.state != LedgerState.IGNORED }
        for (r in affected) {
            db.update("entries", values("possible_duplicate_id" to null), "id=?", arrayOf(r.entry.id))
            if (!r.confirmed && r.entry.state != LedgerState.SYNCED) linkCandidates(db, r.entry.id)
        }
    }

    // A wallet receipt and a bank alert explicitly naming that wallet describe one
    // purchase. Preserve the bank evidence locally without changing the outbound row.
    private fun linkFunding(db: SQLiteDatabase, current: Stored, others: List<Stored>): Boolean {
        if (current.entry.kind != Kind.EXPENSE || others.size != 1) return false
        val pair = listOf(current, others.single())
        val bank = pair.singleOrNull { it.entry.source == Source.BANK && it.fundingWallet != null } ?: return false
        val wallet = pair.singleOrNull { it.entry.source.name == bank.fundingWallet && it.entry.source in setOf(Source.WECHAT,Source.ALIPAY) } ?: return false
        if (!wallet.reliable || bank.reliable || bank.confirmed || bank.feedbackCommitted ||
            bank.entry.state !in setOf(LedgerState.OBSERVED,LedgerState.REVIEW) ||
            wallet.entry.state !in setOf(LedgerState.OBSERVED,LedgerState.READY,LedgerState.SYNCED) ||
            pair.any { it.entry.possibleDuplicateId != null || it.entry.lastError != null } ||
            abs(wallet.entry.occurredAt - bank.entry.occurredAt) > 120_000L ||
            isInFlight(db,bank.entry.id) ||
            exists(db,"SELECT 1 FROM entries WHERE state='FUNDING' AND possible_duplicate_id=?",arrayOf(wallet.entry.id))) return false
        db.update("entries",values("state" to LedgerState.FUNDING.name,"possible_duplicate_id" to wallet.entry.id),
            "id=?",arrayOf(bank.entry.id))
        CaptureTrace.linked(context)
        return true
    }

    private fun linkCandidates(db: SQLiteDatabase, id: String) {
        val current = row(db, id) ?: return
        val item = current.entry
        val amount = item.amountCents ?: return
        if (!item.kind.affectsLight() || item.source == Source.MANUAL) return
        val widestWindow = 48 * 60 * 60 * 1000L
        val candidates = db.rawQuery(
            "SELECT * FROM entries WHERE amount_cents=? AND occurred_at BETWEEN ? AND ? AND kind=? AND id!=? AND state NOT IN ('IGNORED','FUNDING') AND source!='MANUAL' ORDER BY occurred_at,id",
            arrayOf(amount.toString(), (item.occurredAt - widestWindow).toString(), (item.occurredAt + widestWindow).toString(), item.kind.name, id)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(stored(cursor)) } }
        if (linkFunding(db,current,candidates)) return
        for (r in candidates) {
            val other = r.entry
            val crossBank = (other.source == Source.BANK) != (item.source == Source.BANK)
            val window = if (crossBank) widestWindow else 5 * 60 * 1000L
            if (abs(other.occurredAt - item.occurredAt) > window) continue
            // Two different platform order ids in the same source are positive evidence of distinct payments.
            if (other.source == item.source && r.evidence != null && current.evidence != null && r.evidence != current.evidence) continue
            if (item.kind == Kind.REFUND && other.source == item.source && r.originalEvidence != null && current.originalEvidence != null && r.originalEvidence != current.originalEvidence) continue
            db.update("entries", values("possible_duplicate_id" to other.id), "id=?", arrayOf(id))
            if (!r.confirmed && other.state !in setOf(LedgerState.SYNCED, LedgerState.ERROR)) {
                db.update("entries", values("possible_duplicate_id" to id, "state" to LedgerState.REVIEW.name,
                    "last_error" to null), "id=?", arrayOf(other.id))
            }
        }
    }

    private fun validRefund(db: SQLiteDatabase, id: String, originalId: String?, amount: Long?, allowObserved: Boolean = false): Boolean {
        if (originalId == null || originalId == id || amount == null || amount <= 0) return false
        val storedOriginal = row(db, originalId) ?: return false
        val original = storedOriginal.entry
        val trustedObservation = allowObserved && original.state == LedgerState.OBSERVED && original.possibleDuplicateId == null &&
            storedOriginal.reliable && storedOriginal.feedbackCommitted
        if (original.kind != Kind.EXPENSE || (!trustedObservation && original.state !in setOf(LedgerState.READY, LedgerState.SYNCED))) return false
        val originalAmount = original.amountCents ?: return false
        val states = if (allowObserved) "('READY','SYNCED','ERROR','OBSERVED')" else "('READY','SYNCED','ERROR')"
        val refunded = scalar(db, "SELECT COALESCE(SUM(amount_cents),0) FROM entries WHERE original_id=? AND id!=? AND kind='REFUND' AND state IN $states",
            arrayOf(originalId, id))?.toLong() ?: 0L
        return amount <= originalAmount - refunded
    }

    private data class Stored(val entry: LedgerEntry, val reliable: Boolean, val confirmed: Boolean, val evidence: String?, val originalEvidence: String?, val feedbackCommitted: Boolean, val fundingWallet: String?)
    private fun rows(db: SQLiteDatabase): List<Stored> = db.rawQuery("SELECT * FROM entries ORDER BY occurred_at,id", null).use { c -> buildList { while (c.moveToNext()) add(stored(c)) } }
    private fun row(db: SQLiteDatabase, id: String): Stored? = db.rawQuery("SELECT * FROM entries WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) stored(it) else null }
    private fun stored(c: Cursor): Stored {
        fun s(name: String): String = c.getString(c.getColumnIndexOrThrow(name))
        fun optional(name: String): String? = c.getColumnIndexOrThrow(name).let { if (c.isNull(it)) null else c.getString(it) }
        val amount = c.getColumnIndexOrThrow("amount_cents").let { if (c.isNull(it)) null else c.getLong(it) }
        return Stored(LedgerEntry(s("id"), c.getLong(c.getColumnIndexOrThrow("occurred_at")), amount, s("merchant"),
            Source.valueOf(s("source")), Kind.valueOf(s("kind")), LedgerState.valueOf(s("state")), optional("original_id"),
            optional("possible_duplicate_id"), optional("last_error"), c.getLong(c.getColumnIndexOrThrow("captured_at")),
            if (c.getLong(c.getColumnIndexOrThrow("captured_at")) <= 0) "unknown" else if (s("source") == Source.MANUAL.name) "manual" else if (c.getInt(c.getColumnIndexOrThrow("user_confirmed")) == 1) "confirmed" else "passive",
            optional("order_hash")), c.getInt(c.getColumnIndexOrThrow("reliable")) == 1,
            c.getInt(c.getColumnIndexOrThrow("user_confirmed")) == 1, optional("evidence_id"), optional("original_evidence_id"),
            c.getInt(c.getColumnIndexOrThrow("light_feedback_committed")) == 1, optional("funding_wallet"))
    }
    private fun scalar(db: SQLiteDatabase, sql: String, args: Array<String>): String? = db.rawQuery(sql, args).use { if (it.moveToFirst()) it.getString(0) else null }
    private fun exists(db: SQLiteDatabase, sql: String, args: Array<String>): Boolean = db.rawQuery(sql, args).use { it.moveToFirst() }
    private fun isInFlight(db: SQLiteDatabase, id: String): Boolean = exists(db, "SELECT 1 FROM delivery_inflight WHERE entry_id=?", arrayOf(id))
    private fun normalizeEvidence(source: Source, value: String?): String? = value?.takeIf { it.isNotBlank() }?.let {
        if (Regex("^[a-f0-9]{64}$").matches(it)) it else CaptureRules.digest("${source.name}:$it")
    }
    private fun values(vararg items: Pair<String, Any?>): ContentValues = ContentValues().apply {
        for ((key, value) in items) when (value) {
            null -> putNull(key)
            is String -> put(key, value)
            is Long -> put(key, value)
            is Int -> put(key, value)
            else -> error("Unsupported column type")
        }
    }
    private fun <T> transaction(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try { val result = block(db); db.setTransactionSuccessful(); return result } finally { db.endTransaction() }
    }

    private fun <T> withLightFeedback(block: (SQLiteDatabase, (String) -> Unit) -> T): T {
        var feedback: LedgerEntry? = null
        val result = transaction { db ->
            block(db) { id ->
                val saved = row(db, id)
                if (saved != null && !saved.feedbackCommitted && saved.entry.kind.affectsLight() &&
                    saved.entry.amountCents != null && saved.entry.possibleDuplicateId == null &&
                    (saved.confirmed || saved.reliable && saved.entry.state == LedgerState.OBSERVED)
                ) {
                    val entry = saved.entry
                    val originalId = entry.originalId ?: saved.originalEvidence?.takeIf { entry.kind == Kind.REFUND }?.let {
                        scalar(db, "SELECT id FROM entries WHERE source=? AND kind='EXPENSE' AND evidence_id=? AND state!='IGNORED'",
                            arrayOf(entry.source.name, it))
                    }
                    if (entry.kind != Kind.REFUND || saved.confirmed || validRefund(db, id, originalId, entry.amountCents, allowObserved = true)) {
                        db.update("entries", values("light_feedback_committed" to 1, "original_id" to originalId), "id=?", arrayOf(id))
                        feedback = entry.copy(originalId = originalId)
                    }
                }
            }
        }
        // A visual failure must never turn a committed expense into a reported save failure.
        feedback?.let { entry -> runCatching {
            if (onLightFeedback != null) onLightFeedback.invoke(entry)
            else PhoneLight.saved(context.applicationContext, entry, Mirror.movement(readableDatabase, entry.id))
        } }
        return result
    }
}
