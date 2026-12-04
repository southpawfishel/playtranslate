package com.playtranslate.bunpro

import android.content.Context
import com.playtranslate.Prefs

/**
 * "Put this in a deck to study later" — the second place a word can be added,
 * beside the review queue ([BunproLookup.addToReviews]).
 *
 * The two are different on Bunpro's side: a review starts appearing in the
 * user's reviews at once, while a deck item waits in that deck's Learn queue
 * until the user chooses to learn it. So a word already in reviews can still
 * be worth putting in a deck, and the reverse.
 *
 * Only the user's own (custom) decks are offered; official and bookmarked
 * decks cannot be edited.
 */
object BunproDecks {

    /** Title of the unit this app creates in a deck that has none — a deck's
     *  contents live in units, and a new deck starts without one. */
    const val UNIT_TITLE = "PlayTranslate"

    /** Title of the deck the picker offers to create. */
    const val DEFAULT_DECK_TITLE = "PlayTranslate"

    private const val DECK_DESCRIPTION = "Words read with PlayTranslate."

    sealed interface AddResult {
        data object Added : AddResult
        data object AlreadyInDeck : AddResult

        /** [detail] names the call that failed and what Bunpro answered,
         *  e.g. `adding the item: HTTP 422 {"error":…}`. An add is up to
         *  three calls, and "it failed" alone cannot be acted on. */
        data class Failed(val detail: String) : AddResult
    }

    /** The key one deck item is remembered under in
     *  [Prefs.bunproDeckContents]. */
    internal fun contentKey(deckCode: String, type: String, id: Long): String =
        "$deckCode/$type/$id"

    /** The deck last added to, or null when none has been used yet. */
    fun lastDeck(prefs: Prefs): BunproDeck? {
        val code = prefs.bunproLastDeckCode
        val title = prefs.bunproLastDeckTitle
        return if (code.isBlank() || title.isBlank()) null else BunproDeck(code, title)
    }

    /** True when this app has already put the item in [deck]. */
    fun contains(
        prefs: Prefs,
        deck: BunproDeck,
        id: Long,
        type: String = BunproClient.TYPE_VOCAB,
    ): Boolean = contentKey(deck.code, type, id) in prefs.bunproDeckContents

    /** Forgets the remembered deck and what was added to which. Called when
     *  the token changes: both belong to the account that made them. */
    fun forget(prefs: Prefs) {
        prefs.bunproLastDeckCode = ""
        prefs.bunproLastDeckTitle = ""
        prefs.bunproDeckContents = emptySet()
    }

    /** The user's custom decks, or null when they could not be fetched. */
    suspend fun list(ctx: Context): List<BunproDeck>? {
        val prefs = Prefs(ctx.applicationContext)
        if (!BunproLookup.isEnabled(prefs)) return null
        return BunproClient.listDecks(prefs.bunproToken).valueOrNull(prefs)
    }

    /** Creates a deck called [title]; null when it could not be created. */
    suspend fun create(ctx: Context, title: String = DEFAULT_DECK_TITLE): BunproDeck? {
        val prefs = Prefs(ctx.applicationContext)
        if (!BunproLookup.isEnabled(prefs)) return null
        return BunproClient.createDeck(prefs.bunproToken, title, DECK_DESCRIPTION).valueOrNull(prefs)
    }

    /**
     * Adds one item to [deck], into its first unit (created when the deck has
     * none), and remembers the deck as the last one used.
     *
     * The add itself is never retried: a request that failed on the way back
     * may have been carried out.
     */
    suspend fun add(
        ctx: Context,
        deck: BunproDeck,
        id: Long,
        type: String = BunproClient.TYPE_VOCAB,
    ): AddResult {
        val prefs = Prefs(ctx.applicationContext)
        if (!BunproLookup.isEnabled(prefs)) return AddResult.Failed("Bunpro is switched off")
        if (contains(prefs, deck, id, type)) {
            remember(prefs, deck)
            return AddResult.AlreadyInDeck
        }
        val token = prefs.bunproToken
        var reason = ""
        val why: (String) -> Unit = { reason = it }
        val units = BunproClient.listUnits(token, deck.code, why).valueOrNull(prefs)
            ?: return AddResult.Failed("reading the deck: $reason")
        val unitId = units.firstOrNull()
            ?: BunproClient.createUnit(token, deck.code, UNIT_TITLE, why).valueOrNull(prefs)
            ?: return AddResult.Failed("creating a unit: $reason")
        val added = BunproClient.addToDeck(token, deck.code, unitId, id, type, why).valueOrNull(prefs)
            ?: return AddResult.Failed("adding the item: $reason")
        // Remembered either way: an item put there from Bunpro's site or
        // another app is in the deck just the same, and is not sent again.
        prefs.bunproDeckContents = prefs.bunproDeckContents + contentKey(deck.code, type, id)
        remember(prefs, deck)
        return when (added) {
            BunproClient.DeckAdd.ADDED -> AddResult.Added
            BunproClient.DeckAdd.ALREADY_IN_DECK -> AddResult.AlreadyInDeck
        }
    }

    private fun remember(prefs: Prefs, deck: BunproDeck) {
        prefs.bunproLastDeckCode = deck.code
        prefs.bunproLastDeckTitle = deck.title
    }

    /** A rejected token is flagged exactly as the reads and the review add
     *  flag it, so it surfaces as "token not accepted" in Settings. */
    private fun <T> BunproResult<T>.valueOrNull(prefs: Prefs): T? = when (this) {
        is BunproResult.Ok -> value
        BunproResult.Unauthorized -> {
            prefs.bunproTokenRejected = true
            null
        }
        BunproResult.Failed -> null
    }
}
