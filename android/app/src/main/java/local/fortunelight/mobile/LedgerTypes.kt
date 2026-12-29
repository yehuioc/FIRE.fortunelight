package local.fortunelight.mobile

enum class Source { WECHAT, ALIPAY, BANK, MANUAL }
enum class Kind { EXPENSE, INCOME, REFUND, TRANSFER, UNKNOWN }
enum class LedgerState { OBSERVED, REVIEW, READY, SYNCED, IGNORED, ERROR, FUNDING }

/** Only minimal structured evidence leaves the parser. No notification/screen text is stored. */
data class Observation(
    val source: Source,
    val occurredAt: Long,
    val amountCents: Long?,
    val merchant: String,
    val kind: Kind,
    val reliable: Boolean,
    val eventId: String,
    val evidenceId: String? = null,
    val originalEvidenceId: String? = null,
    val orderHash: String? = null,
    val fundingWallet: Source? = null,
    val needsReview: Boolean = false
)

data class LedgerEntry(
    val id: String,
    val occurredAt: Long,
    val amountCents: Long?,
    val merchant: String,
    val source: Source,
    val kind: Kind,
    val state: LedgerState,
    val originalId: String? = null,
    val possibleDuplicateId: String? = null,
    val lastError: String? = null,
    val capturedAt: Long = 0,
    val captureMode: String = "confirmed",
    val orderHash: String? = null
)
