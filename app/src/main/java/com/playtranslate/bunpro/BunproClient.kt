package com.playtranslate.bunpro

import android.util.Log
import com.playtranslate.PtJson
import com.playtranslate.net.PtHttp
import com.playtranslate.translation.KeyStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import androidx.annotation.VisibleForTesting
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Client for the Bunpro frontend API. Stateless — the caller passes the
 * user's API token (see [com.playtranslate.Prefs]) per call.
 *
 * Auth: the account API token from Bunpro's Settings → API page, sent as
 * `Authorization: Bearer` on every request, together with the
 * [API_TOKEN_PARAM] query flag. The flag is Bunpro's experimental opt-in that
 * makes the frontend API accept the account token in place of the
 * `frontend_api_token` session cookie, which expired every two weeks and
 * could only be renewed by logging in again. It is unofficial: Bunpro may
 * change or withdraw it, so a 401 still means "token needs re-entry" rather
 * than a hard failure. Every request is built by [authedRequest], so the flag
 * can't be forgotten on one route.
 *
 * Best-effort throughout: every failure mode collapses to `null`
 * ([searchVocab]) or [KeyStatus.Unreachable] ([validateToken]) so the UI can
 * degrade cleanly.
 */
object BunproClient {

    /** `reviewable_type` values, matching what the API returns. */
    const val TYPE_VOCAB = "Vocab"
    const val TYPE_GRAMMAR = "GrammarPoint"

    private const val TAG = "BunproClient"
    private const val BASE_URL = "https://api.bunpro.jp/api/frontend"

    /** Query flag that switches a frontend-API request to account-API-token
     *  auth. Bunpro's own (deliberately alarming) name for it. */
    internal const val API_TOKEN_PARAM = "dangerously_authenticate_using_api_token"

    /**
     * Path for the add/remove-reviews call, relative to [BASE_URL] — verified
     * against real traffic as
     * `PATCH https://api.bunpro.jp/api/frontend/reviews/update_via_action_type`.
     *
     * Note the method is PATCH, not POST: the call *updates* the user's review
     * set via [addToReviewsBody]'s `action_type`, rather than creating a
     * resource at this path.
     */
    private const val ADD_TO_REVIEWS_PATH = "reviews/update_via_action_type"
    private val JSON = "application/json".toMediaType()
    private const val SNIPPET_CHARS = 120

    /**
     * Encoder for request bodies. Unlike [PtJson.lenient] (tuned for reading),
     * this sets `encodeDefaults = true` so the `options` block and its flags
     * are always written — the API expects the full body, and kotlinx omits
     * default-valued fields otherwise.
     */
    private val requestJson = Json { encodeDefaults = true }

    private val defaultClient: OkHttpClient by lazy {
        PtHttp.clientBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** Replaces the HTTP client in unit tests, which answer requests from an
     *  interceptor instead of the network. Null in production. */
    @VisibleForTesting
    internal var clientOverride: OkHttpClient? = null

    private val client: OkHttpClient get() = clientOverride ?: defaultClient

    /** A request to [path] (relative to [BASE_URL], query allowed) carrying
     *  [token] and the [API_TOKEN_PARAM] flag. The only way requests here are
     *  built. */
    internal fun authedRequest(token: String, path: String): Request.Builder =
        Request.Builder()
            .url(
                "$BASE_URL/$path".toHttpUrl().newBuilder()
                    .addQueryParameter(API_TOKEN_PARAM, "true")
                    .build()
            )
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Accept", "application/json")

    /**
     * Checks a token against `GET /user`. [KeyStatus.Ok] on 200,
     * [KeyStatus.Invalid] on 401/403 (bad/expired token), else
     * [KeyStatus.Unreachable] (offline, 5xx, parse issue). Used by the
     * settings screen's "validate" action.
     */
    suspend fun validateToken(token: String): KeyStatus = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext KeyStatus.Invalid("Token blank")
        val req = authedRequest(token, "user")
            .get()
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> KeyStatus.Ok
                    401, 403 -> KeyStatus.Invalid("HTTP ${resp.code}")
                    else -> KeyStatus.Unreachable
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "validateToken failed: ${e.message}")
            KeyStatus.Unreachable
        }
    }

    /**
     * Searches vocab for [query] (Japanese, romaji, or English) and returns the
     * `vocabs` section — items plus this user's side-loaded SRS reviews (query
     * [BunproSection.srsFor] per item). Grammar is intentionally not requested
     * here (`is_searching_grammar = false`).
     *
     * A 401/403 returns [BunproResult.Unauthorized] rather than a generic
     * failure so the caller can flag the stored token as rejected — see
     * `Prefs.bunproTokenRejected`.
     */
    suspend fun searchVocab(token: String, query: String): BunproResult<BunproSection> =
        withContext(Dispatchers.IO) {
            if (token.isBlank() || query.isBlank()) return@withContext BunproResult.Failed
            val req = authedRequest(token, "search/reviewables_v1_1")
                .post(searchRequestBody(query).toRequestBody(JSON))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 401 || resp.code == 403 -> {
                            Log.d(TAG, "searchVocab($query): token rejected (${resp.code})")
                            BunproResult.Unauthorized
                        }
                        !resp.isSuccessful -> {
                            Log.d(TAG, "searchVocab($query): HTTP ${resp.code}")
                            BunproResult.Failed
                        }
                        else -> {
                            val section = PtJson.lenient
                                .decodeFromString<BunproSearchResponse>(resp.body.string())
                                .vocabs
                            if (section == null) BunproResult.Failed else BunproResult.Ok(section)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "searchVocab($query) failed: ${e.message}")
                BunproResult.Failed
            }
        }

    /**
     * Adds vocab to the user's review queue — the app's only WRITE.
     *
     * Body shape captured from real traffic; note it is a BULK, multi-action
     * endpoint (`action_type` also takes "remove"), and `reviewables` is an
     * array of `[type, id]` tuples rather than objects. We only ever send
     * `"add"`, and only ever one item, but the wire format is the server's.
     *
     * Returns the created [BunproReview] so the caller can render the new SRS
     * standing without a re-search. A 401 yields [BunproResult.Unauthorized] so
     * the rejected-token path stays uniform with the reads.
     */
    suspend fun addToReviews(
        token: String,
        id: Long,
        type: String = TYPE_VOCAB,
    ): BunproResult<BunproReview> =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) return@withContext BunproResult.Failed
            val req = authedRequest(token, ADD_TO_REVIEWS_PATH)
                .patch(addToReviewsBody(listOf(id), type).toRequestBody(JSON))
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 401 || resp.code == 403 -> {
                            Log.d(TAG, "addToReviews($type $id): token rejected (${resp.code})")
                            BunproResult.Unauthorized
                        }
                        !resp.isSuccessful -> {
                            Log.d(TAG, "addToReviews($type $id): HTTP ${resp.code}")
                            BunproResult.Failed
                        }
                        else -> {
                            val review = PtJson.lenient
                                .decodeFromString<BunproAddResponse>(resp.body.string())
                                .data.firstOrNull()?.attributes
                            if (review == null) BunproResult.Failed else BunproResult.Ok(review)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "addToReviews($type $id) failed: ${e.message}")
                BunproResult.Failed
            }
        }

    /**
     * Every grammar point the user has studied, with its SRS state — one
     * unpaginated request.
     *
     * `hydrate_reviewable_index` is misleadingly named: it returns the user's
     * REVIEW RECORDS, not a catalogue. There is no grammar content here at all
     * (no title, meaning or structure), just SRS state keyed by
     * `reviewable_id`. That makes it the relevance signal rather than a source
     * of grammar: on the benchmark corpus, suppressing points the user already
     * knows cut shown matches by 64% while keeping the N3+ material.
     */
    suspend fun studiedGrammar(token: String): BunproResult<List<BunproReview>> =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) return@withContext BunproResult.Failed
            val req = authedRequest(token, "reviews/hydrate_reviewable_index?reviewable_type=GrammarPoint")
                .get()
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    when {
                        resp.code == 401 || resp.code == 403 -> BunproResult.Unauthorized
                        !resp.isSuccessful -> BunproResult.Failed
                        else -> BunproResult.Ok(
                            // Same envelope as the add call — no new DTOs.
                            PtJson.lenient
                                .decodeFromString<BunproAddResponse>(resp.body.string())
                                .data.map { it.attributes },
                        )
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "studiedGrammar failed: ${e.message}")
                BunproResult.Failed
            }
        }

    // ── Decks ────────────────────────────────────────────────────────────
    // Routes and bodies captured from bunpro.jp traffic on 2026-12-01 (first
    // used by GameSentenceMiner's Bunpro client, which this mirrors).
    //
    // A deck is the "study later" half of adding a word: its items wait in
    // the deck's Learn queue and do NOT enter the review queue, which is what
    // [addToReviews] is for.

    /** The user's own (custom) decks. */
    suspend fun listDecks(token: String): BunproResult<List<BunproDeck>> =
        send("listDecks", token, "GET", "decks/my_decks") { body ->
            PtJson.lenient.decodeFromString<BunproDecksResponse>(body)
                .customDecks?.data?.map { it.attributes.toDeck() }
        }

    /** Creates a custom deck called [title] and returns it. */
    suspend fun createDeck(
        token: String,
        title: String,
        description: String = "",
    ): BunproResult<BunproDeck> =
        send("createDeck", token, "POST", "decks/create", createDeckBody(title, description)) { body ->
            PtJson.lenient.decodeFromString<BunproOne<BunproDeckAttributes>>(body)
                .data.attributes.toDeck()
        }

    /** Ids of [deckCode]'s units, in order. A deck's contents live in units,
     *  and a new deck has none. */
    suspend fun listUnits(
        token: String,
        deckCode: String,
        why: ((String) -> Unit)? = null,
    ): BunproResult<List<Long>> {
        if (!isDeckCode(deckCode)) return notADeckCode(why)
        return send("listUnits", token, "GET", "decks/$deckCode/?include=units", why = why) { body ->
            PtJson.lenient.decodeFromString<BunproDeckUnitsResponse>(body)
                .units?.data?.map { it.attributes.id }
        }
    }

    /** Adds a unit called [title] to [deckCode] and returns its id. */
    suspend fun createUnit(
        token: String,
        deckCode: String,
        title: String,
        why: ((String) -> Unit)? = null,
    ): BunproResult<Long> {
        if (!isDeckCode(deckCode)) return notADeckCode(why)
        val body = buildJsonObject {
            put("unit_title", title)
            put("unit_label", "")
        }.toString()
        return send("createUnit", token, "POST", "decks/$deckCode/deck_units", body, why) {
            PtJson.lenient.decodeFromString<BunproOne<BunproUnitAttributes>>(it).data.attributes.id
        }
    }

    /**
     * Puts one item into unit [unitId] of [deckCode] — one item per request,
     * the server's shape. Only [TYPE_VOCAB] has been seen on the wire.
     *
     * Bunpro refuses an item the deck already holds, in any of its units,
     * with a 422 whose body names [ALREADY_IN_DECK_CODE] (verified live on
     * 2026-12-04; the deck is left unchanged). That is the deck being as
     * asked, not a failure, so it comes back as [DeckAdd.ALREADY_IN_DECK].
     */
    suspend fun addToDeck(
        token: String,
        deckCode: String,
        unitId: Long,
        id: Long,
        type: String = TYPE_VOCAB,
        why: ((String) -> Unit)? = null,
    ): BunproResult<DeckAdd> {
        if (!isDeckCode(deckCode)) return notADeckCode(why)
        return send(
            "addToDeck", token, "POST", "decks/$deckCode/deck_contents",
            addToDeckBody(unitId, id, type), why,
            onError = { code, answer ->
                DeckAdd.ALREADY_IN_DECK.takeIf { code == 422 && isAlreadyInDeck(answer) }
            },
        ) { DeckAdd.ADDED }
    }

    /** How [addToDeck] left the deck. */
    enum class DeckAdd { ADDED, ALREADY_IN_DECK }

    /** The error code Bunpro gives an item that is already in the deck:
     *  `{"errors":[{"code":"DECK_CONTENT_ALREADY_IN_DECK","detail":…}]}`. */
    internal const val ALREADY_IN_DECK_CODE = "DECK_CONTENT_ALREADY_IN_DECK"

    private fun isAlreadyInDeck(answer: String): Boolean = try {
        PtJson.lenient.decodeFromString<BunproErrors>(answer)
            .errors.any { it.code == ALREADY_IN_DECK_CODE }
    } catch (e: Exception) {
        false
    }

    private fun notADeckCode(why: ((String) -> Unit)?): BunproResult<Nothing> {
        why?.invoke("not a deck code")
        return BunproResult.Failed
    }

    /** A deck code goes into the request path, so only the shape Bunpro
     *  issues (short, alphanumeric) is ever sent. */
    internal fun isDeckCode(code: String): Boolean =
        code.length in 1..32 && code.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

    /** Bunpro's vanity URL for a deck allows only a-z, 0-9 and hyphens. */
    internal fun deckSlug(title: String): String =
        title.lowercase()
            .map { if (it in 'a'..'z' || it in '0'..'9') it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString("-")
            .ifEmpty { "playtranslate-deck" }

    internal fun createDeckBody(title: String, description: String): String = buildJsonObject {
        putJsonObject("deck") {
            put("title", title)
            put("description", description)
            put("slug", deckSlug(title))
            put("deck_type", "game")
        }
    }.toString()

    internal fun addToDeckBody(unitId: Long, id: Long, type: String = TYPE_VOCAB): String =
        buildJsonObject {
            put("deck_unit_id", unitId)
            put("contentable_type", type)
            put("contentable_id", id)
        }.toString()

    /**
     * One authed call, with the outcome mapping every route here shares:
     * 401/403 is the rejected token, any other failure (HTTP status, network,
     * a body [parse] can't read or returns null for) is [BunproResult.Failed].
     *
     * [why] is told, in a few words, what went wrong whenever the result is
     * not [BunproResult.Ok]: the HTTP status with the start of Bunpro's
     * answer, or what could not be read. [BunproResult.Failed] carries
     * nothing, and a deck add is three calls behind one message, so without
     * this a failure cannot be told apart from any other.
     *
     * [onError] may read a failed status (other than a rejected token) as an
     * answer after all; null from it leaves the call failed.
     */
    private suspend fun <T : Any> send(
        what: String,
        token: String,
        method: String,
        path: String,
        body: String? = null,
        why: ((String) -> Unit)? = null,
        onError: ((code: Int, answer: String) -> T?)? = null,
        parse: (String) -> T?,
    ): BunproResult<T> = withContext(Dispatchers.IO) {
        fun failed(reason: String): BunproResult<T> {
            Log.d(TAG, "$what: $reason")
            why?.invoke(reason)
            return BunproResult.Failed
        }
        if (token.isBlank()) return@withContext failed("no token")
        val req = authedRequest(token, path)
            .method(method, body?.toRequestBody(JSON))
            .build()
        try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.code == 401 || resp.code == 403 -> {
                        Log.d(TAG, "$what: token rejected (${resp.code})")
                        why?.invoke("HTTP ${resp.code}")
                        BunproResult.Unauthorized
                    }
                    !resp.isSuccessful -> {
                        val answer = resp.body.string()
                        onError?.invoke(resp.code, answer)?.let { BunproResult.Ok(it) }
                            ?: failed("HTTP ${resp.code} ${snippet(answer)}".trim())
                    }
                    else -> {
                        val answer = resp.body.string()
                        val value = try {
                            parse(answer)
                        } catch (e: Exception) {
                            return@use failed("unreadable answer (${e.message?.take(80)})")
                        }
                        value?.let { BunproResult.Ok(it) }
                            ?: failed("unexpected answer ${snippet(answer)}".trim())
                    }
                }
            }
        } catch (e: Exception) {
            failed("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** The start of a response body on one line, for a failure message. */
    private fun snippet(body: String): String =
        body.replace(Regex("\\s+"), " ").trim().take(SNIPPET_CHARS)

    /**
     * Encoded add-to-reviews body. Built as raw JSON rather than a
     * `@Serializable` DTO because `reviewables` holds heterogeneous
     * `[String, Long]` tuples, which kotlinx can't express as a data class
     * without a custom serializer. Extracted for testability.
     */
    internal fun addToReviewsBody(
        ids: List<Long>,
        type: String = TYPE_VOCAB,
    ): String = buildJsonObject {
        put("action_type", JsonPrimitive("add"))
        // Explicit null, not omitted — matches the captured request.
        put("deck_id", JsonNull)
        putJsonArray("reviewables") {
            ids.forEach { id ->
                addJsonArray {
                    add(JsonPrimitive(type))
                    add(JsonPrimitive(id))
                }
            }
        }
    }.toString()

    /** Encoded `search/reviewables_v1_1` request body. Extracted for testability
     *  so the exact wire shape (full `options`, both flags) can be asserted. */
    internal fun searchRequestBody(
        query: String,
        searchGrammar: Boolean = false,
        searchVocab: Boolean = true,
    ): String = requestJson.encodeToString(
        BunproSearchRequest(query = query, isSearchingGrammar = searchGrammar, isSearchingVocab = searchVocab)
    )
}
