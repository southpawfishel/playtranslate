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

    private companion object {
        const val SEARCH = """{"vocabs":{"data":[{"id":"7","type":"vocab","attributes":
            {"id":7,"title":"食べる","slug":"食べる","kana":"たべる","meaning":"to eat"}}],"included":[]}}"""
    }
}
