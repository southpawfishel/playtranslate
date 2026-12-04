package com.playtranslate.ui

import android.app.Activity
import android.os.Bundle
import android.os.Looper
import android.view.Display
import com.playtranslate.Prefs
import com.playtranslate.R
import com.playtranslate.bunpro.BunproClient
import com.playtranslate.bunpro.BunproLookup
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

/**
 * The word popup (the lens) states the Bunpro standing of the word it shows,
 * end to end: a real lens, a real lookup answered by a canned Bunpro search,
 * and the row's own markup read back.
 *
 * [BunproPillCoverageTest] and [StyledMetaRowParityTest] scan the source for
 * the wiring; they pass while the pill is missing on screen for any reason
 * that leaves the call sites in place. This one fails when the pill is not
 * in what the popup draws, whatever the reason.
 */
@RunWith(RobolectricTestRunner::class)
class LensBunproPillTest {

    class Host : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_PlayTranslate)
            super.onCreate(savedInstanceState)
        }
    }

    private lateinit var controller: ActivityController<Host>
    private lateinit var lens: MagnifierLens
    private val asked = mutableListOf<String>()

    @Before
    fun setUp() {
        DefinitionShells.reset()
        BunproLookup.clear()
        BunproClient.clientOverride = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                synchronized(asked) { asked += chain.request().url.encodedPath }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(SEARCH.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()
        controller = Robolectric.buildActivity(Host::class.java).setup()
        val activity = controller.get()
        Prefs(activity).apply {
            sourceLang = "ja"
            bunproEnabled = true
        }
        BunproLookup.tokenForTest = "token"
        lens = MagnifierLens(activity, activity.windowManager, Display.DEFAULT_DISPLAY)
        val dm = activity.resources.displayMetrics
        lens.show(dm.widthPixels / 2, dm.heightPixels * 3 / 4, dm.widthPixels, dm.heightPixels)
        lens.makeInteractive()
    }

    @After
    fun tearDown() {
        lens.dismiss()
        controller.pause().stop().destroy()
        BunproClient.clientOverride = null
        BunproLookup.tokenForTest = null
        BunproLookup.clear()
        DefinitionShells.reset()
    }

    private fun section(word: String, reading: String) = LensSection(
        WordDefinitionData(word, reading, emptyList(), freqScore = 0, isCommon = false),
        label = null,
        opens = true,
        anki = true,
    )

    private fun wordRows(): List<DefRow.Word> = lens.shownRowsForTest().filterIsInstance<DefRow.Word>()

    /** Runs the main looper until [done] or the lookup has had its time. */
    private fun await(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
    }

    private fun assertPill(row: DefRow.Word) {
        assertTrue(
            "the popup's row for ${row.data.word} carries no Bunpro standing (asked: $asked)",
            row.data.bunpro is BunproLookup.Outcome.Found,
        )
        val label = BunproBadge.label(controller.get(), row.data.bunpro)!!
        val html = DefRowHtml.html(controller.get(), row, "k0", emptyMap(), "ja")
        assertTrue("the row's markup has no Bunpro chip \"$label\": $html", html.contains(label))
    }

    @Test fun `the popup's word shows its Bunpro standing`() {
        lens.setDefinitions(section("食べる", "たべる"))
        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        assertEquals(listOf("食べる"), wordRows().map { it.data.word })
        assertPill(wordRows().single())
    }

    /**
     * The tap on a word: the popup's window is created and its rows bound in
     * one main-thread step, and the word's standing is already known (the
     * Words card asked about every word of the capture), so the answer comes
     * back in that same step, before the new window has attached its views.
     * The pill was dropped there, for good, by an "is the view attached"
     * check that read "not yet" as "gone".
     */
    @Test fun `a word whose standing is already known shows it in a popup opened in the same step`() {
        lens.dismiss()
        val activity = controller.get()
        kotlinx.coroutines.runBlocking { BunproLookup.outcomeFor(activity, "食べる") }
        assertEquals("the standing is cached before the popup opens", 1, asked.size)

        lens = MagnifierLens(activity, activity.windowManager, Display.DEFAULT_DISPLAY)
        val dm = activity.resources.displayMetrics
        // No looper turn between the window's creation and the bind.
        lens.show(dm.widthPixels / 2, dm.heightPixels * 3 / 4, dm.widthPixels, dm.heightPixels)
        lens.setDefinitions(section("食べる", "たべる"))
        lens.makeInteractive()

        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        assertPill(wordRows().single())
        assertEquals("answered from the cache", 1, asked.size)
    }

    @Test fun `the standing survives a rebind and reaches every section`() {
        val primary = section("食べる", "たべる")
        lens.setDefinitions(primary)
        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        lens.setSplitDefinitions(
            primary, listOf(section("食べる", "たべる")),
            secondariesOnTop = false, loadMore = null, scroll = LensScroll.Top,
        )
        await { wordRows().size == 2 && wordRows().all { it.data.bunpro is BunproLookup.Outcome.Found } }
        assertEquals(2, wordRows().size)
        wordRows().forEach(::assertPill)
    }

    // ── The pill is a button ─────────────────────────────────────────────

    private fun html(row: DefRow.Word) = DefRowHtml.html(controller.get(), row, "k0", emptyMap(), "ja")

    /**
     * The pill in the popup was a label: a tap on it did nothing, and the
     * word could only be added from its full page. With an owner listening
     * (every owner of a lens is, below) the pill is a button of its row,
     * and its tap reaches the owner with the word and the standing shown,
     * the lens out of the alert's way first.
     */
    @Test fun `a tap on the popup's pill offers the add`() {
        val tapped = mutableListOf<Pair<String, BunproLookup.Outcome>>()
        lens.onBunproPill = { word, outcome -> tapped += word to outcome }
        lens.setDefinitions(section("食べる", "たべる"))
        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        val row = wordRows().single()

        val button = "data-act=\"${DefAction.BUNPRO}\""
        assertTrue("the pill is not a button in the row's markup: ${html(row)}", html(row).contains(button))
        // The pill's own element carries the action, not something around it.
        val chip = Regex("<span[^>]*$button[^>]*>.*?</span>").find(html(row))?.value.orEmpty()
        assertTrue("the button is not the pill: $chip", chip.contains(BunproBadge.label(controller.get(), row.data.bunpro)!!))

        lens.tapRowForTest(row.id, DefAction.BUNPRO)
        assertEquals(listOf("食べる" to row.data.bunpro), tapped)
        assertTrue("the lens stands over the alert its pill raised", lens.shownRowsForTest().isEmpty())
    }

    @Test fun `with no owner listening the pill stays a label`() {
        lens.setDefinitions(section("食べる", "たべる"))
        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        assertPill(wordRows().single())
        assertTrue(!html(wordRows().single()).contains("data-act=\"${DefAction.BUNPRO}\""))
    }

    @Test fun `a pill with nothing to act on is a label`() {
        val absent = BunproBadge.metaChip(controller.get(), BunproLookup.Outcome.Absent, tappable = true)!!
        assertEquals(null, absent.act)
        val found = wordRowsAfterLookup().data.bunpro
        assertEquals(DefAction.BUNPRO, BunproBadge.metaChip(controller.get(), found, tappable = true)!!.act)
        assertEquals(null, BunproBadge.metaChip(controller.get(), found)!!.act)
    }

    private fun wordRowsAfterLookup(): DefRow.Word {
        lens.setDefinitions(section("食べる", "たべる"))
        await { wordRows().firstOrNull()?.data?.bunpro is BunproLookup.Outcome.Found }
        return wordRows().single()
    }

    /** A lens whose owner does not listen draws a label again, silently:
     *  every owner that wires a lens's alerts wires this one. */
    @Test fun `every owner of a lens answers its pill`() {
        val root = listOf(
            java.io.File("src/main/java/com/playtranslate/ui"),
            java.io.File("app/src/main/java/com/playtranslate/ui"),
        ).firstOrNull { it.isDirectory } ?: error("source root not found")
        val owners = root.listFiles()!!.filter { it.extension == "kt" && it.name != "MagnifierLens.kt" }
            .filter { it.readText().contains(".onExplainNeedsModel = ") }
        assertTrue("no lens owner found", owners.isNotEmpty())
        owners.forEach {
            assertTrue(
                "${it.name} wires a lens's alerts but not its Bunpro pill",
                it.readText().contains(".onBunproPill = "),
            )
        }
    }

    private companion object {
        const val SEARCH = """{"vocabs":{"data":[{"id":"7","type":"vocab","attributes":
            {"id":7,"title":"食べる","slug":"食べる","kana":"たべる","meaning":"to eat"}}],"included":[]}}"""
    }
}
