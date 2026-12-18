package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.AddShowResult
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PodcastSearchResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddShowModelTest {
    private val url = "https://example.com/feed.xml"
    private val gate = CompletableDeferred<AddShowResult>()
    private var checks = 0
    private var added: AddShowResult.Success? = null

    private fun model(query: String = "", found: Result<List<PodcastSearchResult>> = Result.success(emptyList())) = AddShowModel(
        Overlay.AddShow(query), CoroutineScope(Dispatchers.Unconfined),
        find = { found }, add = { _, _, _ -> checks++; gate.await() }, debounceMs = 0L, onAdded = { added = it },
    )

    @Test fun doubleTapChecksOnceThenAdds() {
        val m = model()
        m.check(url); m.check(url)
        assertEquals(1, checks)
        gate.complete(AddShowResult.Success(Feed("a", url, "Trailblazers")))
        assertEquals("a", added?.feed?.id)
        assertNull(m.checking)
    }

    @Test fun cancelIsNotAFailure() {
        val m = model()
        m.check(url)
        m.cancelCheck()
        gate.complete(AddShowResult.Failure("No feed found"))
        assertNull(m.checking)
        assertNull(m.failure)
    }

    @Test fun typingClearsTheFailure() {
        val m = model()
        m.check(url)
        gate.complete(AddShowResult.Failure("No feed found", true, "trailblazers"))
        assertNotNull(m.failure)
        m.edit("trailblazers")
        assertNull(m.failure)
    }

    @Test fun prefilledQuerySearchesAndDropsDuplicates() {
        val show = PodcastSearchResult("Trailblazers", "", url, "", 74)
        val m = model("trailblazers", Result.success(listOf(show, show)))
        assertEquals(listOf(show), m.results)
        assertEquals("trailblazers", m.resultsFor)
    }

    @Test fun failedSearchIsNotAnEmptyAnswer() {
        val m = model("trailblazers", Result.failure(java.io.IOException()))
        assertTrue(m.searchFailed)
        assertNull(m.resultsFor)
    }

    @Test fun aShowThatNeverLoadedCanBeAddedAgain() {
        val ghost = Feed("a", url, url)
        assertNull(LibraryIndex(listOf(ghost)).find(url))
        assertNotNull(LibraryIndex(listOf(ghost.copy(episodeCount = 3))).find(url))
    }

    @Test fun spotifySearchMatchesPopulateResultsAndNoticeWithoutAutoSubscribing() {
        val show = PodcastSearchResult("Trailblazers with Walter Isaacson", "Dell", url, "", 74)
        val m = model()
        m.check("https://open.spotify.com/show/abc123")
        gate.complete(
            AddShowResult.SearchMatches(
                query = "Trailblazers with Walter Isaacson",
                results = listOf(show),
                message = "Spotify links don't include a public RSS feed — choose the show below to add it.",
            ),
        )
        assertNull(added)
        assertNull(m.checking)
        assertNull(m.failure)
        assertEquals("Trailblazers with Walter Isaacson", m.text)
        assertEquals(listOf(show), m.results)
        assertEquals("Trailblazers with Walter Isaacson", m.resultsFor)
        assertNotNull(m.notice)
    }
}
