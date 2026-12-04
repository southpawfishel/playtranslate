package com.playtranslate.bunpro

import com.playtranslate.translation.KeyStatus
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Locks [BunproClient] to API-token auth: every route carries the token as a
 * Bearer header AND the [BunproClient.API_TOKEN_PARAM] flag, keeps its own
 * query, and maps 401/403 to the rejected-token outcome. Requests never leave
 * the process — an interceptor records each one and answers it.
 */
class BunproClientAuthTest {

    private val token = "test-api-token"
    private val seen = mutableListOf<Request>()
    private var replyCode = 200
    private var replyBody = "{}"

    @Before
    fun setUp() {
        BunproClient.clientOverride = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                seen += req
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(replyCode)
                    .message("test")
                    .body(replyBody.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
    }

    @After
    fun tearDown() {
        BunproClient.clientOverride = null
    }

    private fun assertAuthed(req: Request, method: String, path: String) {
        assertEquals(method, req.method)
        assertEquals("https", req.url.scheme)
        assertEquals("api.bunpro.jp", req.url.host)
        assertEquals("/api/frontend/$path", req.url.encodedPath)
        assertEquals("true", req.url.queryParameter(BunproClient.API_TOKEN_PARAM))
        assertEquals("Bearer $token", req.header("Authorization"))
        assertEquals("application/json", req.header("Accept"))
    }

    // ── Request shape, per route ─────────────────────────────────────────

    @Test
    fun `validateToken pings user with the API token`() = runBlocking {
        assertEquals(KeyStatus.Ok, BunproClient.validateToken(token))
        assertAuthed(seen.single(), "GET", "user")
    }

    @Test
    fun `searchVocab posts the search with the API token`() = runBlocking {
        replyBody = """{"vocabs":{"data":[],"included":[]}}"""
        val result = BunproClient.searchVocab(token, "肺")
        assertTrue(result is BunproResult.Ok)
        assertAuthed(seen.single(), "POST", "search/reviewables_v1_1")
    }

    @Test
    fun `addToReviews patches with the API token`() = runBlocking {
        replyBody = """{"data":[{"id":"1","type":"review","attributes":{"id":1,"reviewable_id":42,"reviewable_type":"Vocab"}}]}"""
        val result = BunproClient.addToReviews(token, 42L)
        assertEquals(42L, (result as BunproResult.Ok).value.reviewableId)
        assertAuthed(seen.single(), "PATCH", "reviews/update_via_action_type")
    }

    @Test
    fun `studiedGrammar keeps its own query beside the flag`() = runBlocking {
        replyBody = """{"data":[]}"""
        val result = BunproClient.studiedGrammar(token)
        assertTrue(result is BunproResult.Ok)
        val req = seen.single()
        assertAuthed(req, "GET", "reviews/hydrate_reviewable_index")
        assertEquals("GrammarPoint", req.url.queryParameter("reviewable_type"))
    }

    // ── Decks ────────────────────────────────────────────────────────────

    private val deckJson =
        """{"attributes":{"id":15207,"deck_code":"5tylxy","title":"FF7","vocab_count":1}}"""
    private val unitJson =
        """{"attributes":{"id":72298,"deck_id":15207,"unit_title":"Unit 1"}}"""

    private fun bodyOf(req: Request): String =
        okio.Buffer().also { req.body!!.writeTo(it) }.readUtf8()

    @Test
    fun `listDecks reads only the user's own decks`() = runBlocking {
        replyBody = """{"custom_decks":{"data":[$deckJson]},"bookmarked_decks":{"data":[]}}"""
        val result = BunproClient.listDecks(token)
        assertEquals(listOf(BunproDeck("5tylxy", "FF7")), (result as BunproResult.Ok).value)
        assertAuthed(seen.single(), "GET", "decks/my_decks")
    }

    @Test
    fun `a decks response without the custom section is a failure, not an empty list`() = runBlocking {
        replyBody = """{"unexpected":true}"""
        assertEquals(BunproResult.Failed, BunproClient.listDecks(token))
    }

    @Test
    fun `createDeck posts the title with an ascii slug`() = runBlocking {
        replyCode = 201
        replyBody = """{"data":$deckJson}"""
        val result = BunproClient.createDeck(token, "FF7 Remake!", "d")
        assertEquals("5tylxy", (result as BunproResult.Ok).value.code)
        assertAuthed(seen.single(), "POST", "decks/create")
        assertEquals(
            """{"deck":{"title":"FF7 Remake!","description":"d","slug":"ff7-remake","deck_type":"game"}}""",
            bodyOf(seen.single()),
        )
    }

    @Test
    fun `a title with nothing a slug can hold still gets one`() {
        assertEquals("playtranslate-deck", BunproClient.deckSlug("ゲーム"))
    }

    @Test
    fun `listUnits asks for the deck with its units`() = runBlocking {
        replyBody = """{"deck":{"data":$deckJson},"units":{"data":[$unitJson]}}"""
        val result = BunproClient.listUnits(token, "5tylxy")
        assertEquals(listOf(72298L), (result as BunproResult.Ok).value)
        val req = seen.single()
        assertAuthed(req, "GET", "decks/5tylxy/")
        assertEquals("units", req.url.queryParameter("include"))
    }

    @Test
    fun `createUnit posts the unit title`() = runBlocking {
        replyCode = 201
        replyBody = """{"data":$unitJson}"""
        val result = BunproClient.createUnit(token, "5tylxy", "PlayTranslate")
        assertEquals(72298L, (result as BunproResult.Ok).value)
        assertAuthed(seen.single(), "POST", "decks/5tylxy/deck_units")
        assertEquals("""{"unit_title":"PlayTranslate","unit_label":""}""", bodyOf(seen.single()))
    }

    @Test
    fun `addToDeck posts one item into the unit`() = runBlocking {
        replyCode = 201
        val result = BunproClient.addToDeck(token, "5tylxy", 72298L, 791L)
        assertEquals(BunproResult.Ok(BunproClient.DeckAdd.ADDED), result)
        assertAuthed(seen.single(), "POST", "decks/5tylxy/deck_contents")
        assertEquals(
            """{"deck_unit_id":72298,"contentable_type":"Vocab","contentable_id":791}""",
            bodyOf(seen.single()),
        )
    }

    @Test
    fun `a deck code that is not one never reaches the network`() = runBlocking {
        for (bad in listOf("", "../user", "a/b", "5tylxy?x=1", "デッキ")) {
            assertEquals(BunproResult.Failed, BunproClient.listUnits(token, bad))
            assertEquals(BunproResult.Failed, BunproClient.createUnit(token, bad, "u"))
            assertEquals(BunproResult.Failed, BunproClient.addToDeck(token, bad, 1L, 2L))
        }
        assertTrue(seen.isEmpty())
    }

    /** Bunpro's own answer to a second add of 現在 to a deck holding it,
     *  captured live on 2026-12-04. */
    @Test
    fun `an item the deck already holds is not a failed add`() = runBlocking {
        replyCode = 422
        replyBody =
            """{"errors":[{"code":"DECK_CONTENT_ALREADY_IN_DECK","detail":"Content is already in this deck"}]}"""
        assertEquals(
            BunproResult.Ok(BunproClient.DeckAdd.ALREADY_IN_DECK),
            BunproClient.addToDeck(token, "5tylxy", 72298L, 2960L),
        )
        // Any other refusal, and the same code on another status, stay failures.
        replyBody = """{"errors":[{"code":"DECK_UNIT_NOT_FOUND","detail":"x"}]}"""
        assertEquals(BunproResult.Failed, BunproClient.addToDeck(token, "5tylxy", 72298L, 2960L))
        replyCode = 500
        replyBody = """{"errors":[{"code":"DECK_CONTENT_ALREADY_IN_DECK"}]}"""
        assertEquals(BunproResult.Failed, BunproClient.addToDeck(token, "5tylxy", 72298L, 2960L))
    }

    @Test
    fun `a failed deck call says what Bunpro answered`() = runBlocking {
        var why = ""
        replyCode = 422
        replyBody = "{\"error\":\n  \"Unit is full\"}"
        assertEquals(BunproResult.Failed, BunproClient.addToDeck(token, "5tylxy", 1L, 2L) { why = it })
        assertEquals("""HTTP 422 {"error": "Unit is full"}""", why)

        replyCode = 200
        replyBody = """{"deck":{}}"""
        assertEquals(BunproResult.Failed, BunproClient.listUnits(token, "5tylxy") { why = it })
        assertEquals("""unexpected answer {"deck":{}}""", why)

        replyBody = "<html>"
        assertEquals(BunproResult.Failed, BunproClient.createUnit(token, "5tylxy", "u") { why = it })
        assertTrue(why, why.startsWith("unreadable answer ("))

        assertEquals(BunproResult.Failed, BunproClient.listUnits(token, "../x") { why = it })
        assertEquals("not a deck code", why)

        replyCode = 401
        assertEquals(BunproResult.Unauthorized, BunproClient.listUnits(token, "5tylxy") { why = it })
        assertEquals("HTTP 401", why)
    }

    @Test
    fun `a rejected token reads as rejected on the deck routes`() = runBlocking {
        replyCode = 401
        assertEquals(BunproResult.Unauthorized, BunproClient.listDecks(token))
        assertEquals(BunproResult.Unauthorized, BunproClient.createDeck(token, "t"))
        assertEquals(BunproResult.Unauthorized, BunproClient.listUnits(token, "5tylxy"))
        assertEquals(BunproResult.Unauthorized, BunproClient.createUnit(token, "5tylxy", "u"))
        assertEquals(BunproResult.Unauthorized, BunproClient.addToDeck(token, "5tylxy", 1L, 2L))
    }

    @Test
    fun `the flag appears exactly once`() {
        val url = BunproClient.authedRequest(token, "user").build().url
        assertEquals(listOf("true"), url.queryParameterValues(BunproClient.API_TOKEN_PARAM))
    }

    // ── Rejection handling ───────────────────────────────────────────────

    @Test
    fun `a rejected token reads as rejected on every route`() = runBlocking {
        for (code in listOf(401, 403)) {
            replyCode = code
            assertTrue(BunproClient.validateToken(token) is KeyStatus.Invalid)
            assertEquals(BunproResult.Unauthorized, BunproClient.searchVocab(token, "肺"))
            assertEquals(BunproResult.Unauthorized, BunproClient.addToReviews(token, 42L))
            assertEquals(BunproResult.Unauthorized, BunproClient.studiedGrammar(token))
        }
    }

    @Test
    fun `a server error is not blamed on the token`() = runBlocking {
        replyCode = 500
        assertEquals(KeyStatus.Unreachable, BunproClient.validateToken(token))
        assertEquals(BunproResult.Failed, BunproClient.searchVocab(token, "肺"))
    }

    @Test
    fun `a blank token never reaches the network`() = runBlocking {
        assertTrue(BunproClient.validateToken("") is KeyStatus.Invalid)
        assertEquals(BunproResult.Failed, BunproClient.searchVocab("", "肺"))
        assertEquals(BunproResult.Failed, BunproClient.studiedGrammar(""))
        assertTrue(seen.isEmpty())
    }
}
