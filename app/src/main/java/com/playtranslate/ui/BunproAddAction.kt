package com.playtranslate.ui

import android.content.Context
import android.widget.Toast
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.bunpro.BunproDeck
import com.playtranslate.bunpro.BunproDecks
import com.playtranslate.bunpro.BunproGrammarLookup
import com.playtranslate.bunpro.BunproLookup
import com.playtranslate.overlayThemedContext
import com.playtranslate.themeColor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Adding to Bunpro — the writes this app makes to the user's account.
 *
 * There are two places an item can go, and they are different things on
 * Bunpro's side: the **review queue**, where it starts appearing in the user's
 * reviews at once, and a **deck**, where it waits to be learned later (see
 * [BunproDecks]). A word offers both; a grammar point offers the review queue
 * only, as the deck route has only been seen carrying vocabulary.
 *
 * It lives here, rather than in each surface, because the two kinds of Bunpro
 * content (vocabulary and grammar points) were drifting apart: vocab was added
 * by tapping its status pill behind a confirmation, grammar by a bare "+"
 * button that fired immediately. Every surface now routes through here, so
 * the alert, the wording, and the toast are stated once.
 *
 * No write happens on the first tap, and that is deliberate: this modifies
 * the user's account on a server, and a badge is a small target to hit by
 * accident. Every add is a button in an alert that names what it does.
 */
object BunproAddAction {

    /**
     * Asks where vocabulary [word] should go, then adds it there: to the
     * review queue (offered only while it is not in it), to the deck last
     * used, or to a deck picked from the user's own.
     *
     * [onResult] reports whether the word is now in the REVIEW QUEUE — what
     * the caller's pill shows — and is called for EVERY ending: `false` for a
     * cancelled alert, a failed add, and an add to a deck, which leaves the
     * review queue as it was. A caller that disabled its pill for the
     * duration has to be told when the user backs out, or the control stays
     * dead until the row is rebuilt. Only a genuine attempt is toasted;
     * cancelling says nothing.
     *
     * [present] shows an alert: it is handed what fills the alert and makes
     * the builder for where the caller lives, as the results page's hosts do
     * (`TranslationResultContent.Host.showAlert`). The default suits
     * activity-hosted surfaces; an over-game host passes its own, since a
     * plain show() would wait for an activity that is not in front. It is
     * called a second time when the user goes on to the deck picker.
     */
    fun addWord(
        ctx: Context,
        scope: CoroutineScope,
        word: String,
        status: BunproLookup.WordStatus,
        present: ((OverlayAlert.Builder) -> Unit) -> Unit = { OverlayAlert.Builder(ctx).also(it).show() },
        onResult: (Boolean) -> Unit = {},
    ) {
        val prefs = Prefs(ctx.applicationContext)
        val accent = ctx.themeColor(R.attr.ptAccent)
        val studied = status.srs.studied
        // The one-tap deck, unless the word is already in it.
        val lastDeck = BunproDecks.lastDeck(prefs)
            ?.takeUnless { BunproDecks.contains(prefs, it, status.vocabId) }
        present { alert ->
            alert
                .setTitle(ctx.getString(R.string.word_bunpro_choose_title))
                .setMessage(
                    ctx.getString(
                        if (studied) R.string.word_bunpro_choose_message_studied
                        else R.string.word_bunpro_choose_message,
                        word,
                    )
                )
            if (!studied) {
                alert.addButton(ctx.getString(R.string.word_bunpro_choose_reviews), accent) {
                    scope.launch {
                        report(ctx, BunproLookup.addToReviews(ctx, word, status), onResult)
                    }
                }
            }
            if (lastDeck != null) {
                alert.addButton(
                    ctx.getString(R.string.word_bunpro_choose_deck_fmt, lastDeck.title), accent,
                ) {
                    scope.launch { addToDeck(ctx, lastDeck, status.vocabId, onResult) }
                }
            }
            alert
                .addButton(
                    ctx.getString(
                        if (lastDeck != null) R.string.word_bunpro_choose_other_deck
                        else R.string.word_bunpro_choose_pick_deck
                    ),
                    accent,
                ) { pickDeck(ctx, scope, status.vocabId, present, onResult) }
                .addCancelButton(ctx.getString(R.string.word_bunpro_add_cancel)) { onResult(false) }
        }
    }

    /**
     * A tap on a word's Bunpro pill on a surface that raises its alerts on
     * [target] (the word popup: over a game, in an activity): the near
     * misses for a word Bunpro could not place, the add for one it has, and
     * nothing for any other standing, as the full page's pill does
     * ([BunproBadge.isActionable]).
     *
     * [scope] has to outlive the surface the pill was on: the popup is
     * gone by the time its alert shows.
     */
    internal fun pillTapped(
        target: TtsAlertTarget,
        scope: CoroutineScope,
        word: String,
        outcome: BunproLookup.Outcome,
    ) {
        // Themed as the alert themes its own: an over-game context's theme
        // is the platform's and has none of the app's colours.
        val ctx = overlayThemedContext(target.context)
        when (outcome) {
            is BunproLookup.Outcome.Inconclusive -> {
                val lines = BunproBadge.candidateLines(ctx, outcome)
                if (lines.isEmpty()) return
                showAlertOn(target) {
                    setTitle(ctx.getString(R.string.word_bunpro_maybe_dialog_title))
                        .setMessage(
                            ctx.getString(R.string.word_bunpro_maybe_dialog_intro, word) +
                                "\n\n" + lines.joinToString("\n")
                        )
                        .addCancelButton(ctx.getString(R.string.word_bunpro_maybe_dialog_close))
                }
            }
            is BunproLookup.Outcome.Found -> addWord(
                ctx, scope, word, outcome.status,
                present = { fill -> showAlertOn(target) { fill(this) } },
            )
            else -> Unit
        }
    }

    /**
     * Fetches the user's decks and shows them as a picker; the chosen deck
     * gets vocab [vocabId]. A deck this app already put it in is ticked, and
     * choosing it only says so. The footer offers to make a deck named
     * [BunproDecks.DEFAULT_DECK_TITLE] while the account has none by that
     * name, so an account with no custom deck is not a dead end.
     */
    private fun pickDeck(
        ctx: Context,
        scope: CoroutineScope,
        vocabId: Long,
        present: ((OverlayAlert.Builder) -> Unit) -> Unit,
        onResult: (Boolean) -> Unit,
    ) {
        scope.launch {
            val decks = BunproDecks.list(ctx)
            if (decks == null) {
                toast(ctx, ctx.getString(R.string.word_bunpro_decks_failed))
                onResult(false)
                return@launch
            }
            val prefs = Prefs(ctx.applicationContext)
            val accent = ctx.themeColor(R.attr.ptAccent)
            present { alert ->
                alert
                    .setTitle(ctx.getString(R.string.word_bunpro_deck_pick_title))
                    .setMessage(
                        ctx.getString(
                            if (decks.isEmpty()) R.string.word_bunpro_deck_pick_empty
                            else R.string.word_bunpro_deck_pick_message
                        )
                    )
                decks.forEach { deck ->
                    val label =
                        if (BunproDecks.contains(prefs, deck, vocabId)) {
                            ctx.getString(R.string.word_bunpro_deck_in_fmt, deck.title)
                        } else deck.title
                    alert.addButton(label, accent) {
                        scope.launch { addToDeck(ctx, deck, vocabId, onResult) }
                    }
                }
                alert.beginFooter()
                if (decks.none { it.title == BunproDecks.DEFAULT_DECK_TITLE }) {
                    alert.addOutlinedButton(
                        ctx.getString(
                            R.string.word_bunpro_deck_create_fmt, BunproDecks.DEFAULT_DECK_TITLE,
                        )
                    ) {
                        scope.launch {
                            val deck = BunproDecks.create(ctx)
                            if (deck == null) {
                                toast(ctx, ctx.getString(R.string.word_bunpro_deck_create_failed))
                                onResult(false)
                            } else {
                                addToDeck(ctx, deck, vocabId, onResult)
                            }
                        }
                    }
                }
                alert.addCancelButton(ctx.getString(R.string.word_bunpro_add_cancel)) {
                    onResult(false)
                }
            }
        }
    }

    /** Adds to [deck] and says how it went. Always reports `false`: a deck
     *  add leaves the review queue, which is what [addWord]'s result is
     *  about, as it was. */
    private suspend fun addToDeck(
        ctx: Context,
        deck: BunproDeck,
        vocabId: Long,
        onResult: (Boolean) -> Unit,
    ) {
        val result = BunproDecks.add(ctx, deck, vocabId)
        val message = when (result) {
            BunproDecks.AddResult.Added ->
                ctx.getString(R.string.word_bunpro_deck_added_fmt, deck.title)
            BunproDecks.AddResult.AlreadyInDeck ->
                ctx.getString(R.string.word_bunpro_deck_already_fmt, deck.title)
            is BunproDecks.AddResult.Failed ->
                ctx.getString(R.string.word_bunpro_deck_add_failed_fmt, result.detail)
        }
        // A failure names the call and Bunpro's answer, which takes reading.
        toast(ctx, message, long = result is BunproDecks.AddResult.Failed)
        onResult(false)
    }

    /** Confirm, then add the grammar point [title] (`pointId`). Same
     *  [onResult] contract as [addWord]. */
    fun confirmAddGrammar(
        ctx: Context,
        scope: CoroutineScope,
        title: String,
        pointId: Long,
        present: ((OverlayAlert.Builder) -> Unit) -> Unit = { OverlayAlert.Builder(ctx).also(it).show() },
        onResult: (Boolean) -> Unit = {},
    ) {
        confirm(
            ctx, ctx.getString(R.string.word_bunpro_add_grammar_message, title), present,
            onConfirm = {
                scope.launch {
                    report(ctx, BunproGrammarLookup.addToReviews(ctx, pointId), onResult)
                }
            },
            onCancel = { onResult(false) },
        )
    }

    private fun confirm(
        ctx: Context,
        message: String,
        present: ((OverlayAlert.Builder) -> Unit) -> Unit,
        onConfirm: () -> Unit,
        onCancel: () -> Unit,
    ) = present { alert ->
        alert
            .setTitle(ctx.getString(R.string.word_bunpro_add_title))
            .setMessage(message)
            .addButton(
                label = ctx.getString(R.string.word_bunpro_add_confirm),
                color = ctx.themeColor(R.attr.ptAccent),
            ) { onConfirm() }
            // Fires on the cancel button, the scrim, back, and a lifecycle
            // pause — every way out that isn't the confirm button.
            .addCancelButton(ctx.getString(R.string.word_bunpro_add_cancel)) { onCancel() }
    }

    /** The toast is fired against the application context so it survives the
     *  surface that started the add going away mid-request. */
    private fun report(ctx: Context, ok: Boolean, onResult: (Boolean) -> Unit) {
        toast(
            ctx,
            ctx.getString(if (ok) R.string.word_bunpro_add_done else R.string.word_bunpro_add_failed),
        )
        onResult(ok)
    }

    private fun toast(ctx: Context, message: String, long: Boolean = false) {
        Toast.makeText(
            ctx.applicationContext, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
        ).show()
    }
}
