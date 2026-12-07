package com.rioikeda.newslisten.podcast

import com.rioikeda.newslisten.catalog.app.EpisodeCatalog
import com.rioikeda.newslisten.catalog.domain.Episode
import com.rioikeda.newslisten.catalog.domain.EpisodeGlossaryEntry
import com.rioikeda.newslisten.catalog.domain.EpisodeKind
import com.rioikeda.newslisten.catalog.domain.EpisodeQuizQuestion
import com.rioikeda.newslisten.catalog.domain.EpisodeSourceKind
import com.rioikeda.newslisten.catalog.domain.EpisodeTranscriptSegment
import com.rioikeda.newslisten.learning.app.FakeLearningApi
import com.rioikeda.newslisten.learning.app.testLearningCommands
import com.rioikeda.newslisten.network.AudioCacheManager
import com.rioikeda.newslisten.network.FakeFileSystem
import com.rioikeda.newslisten.network.StubNetworkMonitor
import com.rioikeda.newslisten.podcast.app.NowPlaying
import com.rioikeda.newslisten.podcast.app.OfflineLibrary
import com.rioikeda.newslisten.podcast.app.PlaybackCoordinator
import com.rioikeda.newslisten.podcast.app.PlayerController
import com.rioikeda.newslisten.podcast.app.newPositionWiring
import com.rioikeda.newslisten.podcast.domain.PlaybackSession
import com.rioikeda.newslisten.podcast.ui.PodcastViewModel
import com.rioikeda.newslisten.preferences.InMemoryPreferencesStore
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 字幕・語彙・クイズを 2 件ずつ持つ再生可能な Episode。`PodcastResponse` を経由せず domain の工場で作る
 * （NowPlaying の公開面の検証と、読み取り用の写像の検証が同じ値を使う）。
 */
internal fun playableWithContent(id: String): Episode.Playable = Episode.Playable.create(
    id = id,
    kind = EpisodeKind.Single,
    title = "title-$id",
    japaneseIntroText = "intro-$id",
    difficultyCode = "toeic_600",
    durationSeconds = 300,
    createdAt = "2026-07-01T00:00:00Z",
    resumeHintSeconds = 0.0,
    articleIds = listOf("a1"),
    transcript = listOf(
        EpisodeTranscriptSegment("A", "hello", null),
        EpisodeTranscriptSegment("B", "world", "host"),
    ),
    glossary = listOf(
        EpisodeGlossaryEntry("term1", "意味1", "example1"),
        EpisodeGlossaryEntry("term2", "意味2", "example2"),
    ),
    quiz = listOf(
        EpisodeQuizQuestion("q1", listOf("o1", "o2")),
        EpisodeQuizQuestion("q2", listOf("o3", "o4")),
    ),
    sourceKind = EpisodeSourceKind.Unknown,
    sourceArticles = emptyList(),
    audioUrl = "https://example.com/$id.mp3",
)

/**
 * 公開面 [NowPlaying] の読み取り専用性の検証（android-check-06・android-dec-33）。
 *
 * [NowPlaying] の `segments`・`vocabulary`・`quiz` は [Episode.Playable] の読み取り専用 list をそのまま持つ。
 * 型の上では List でも実体が書き換え可能だと、読み手が cast して `session` の中身まで変えられる。
 *
 * あわせて、画面が再生の中の型を参照せず、再生中を [NowPlaying] から読むことをソースの構造で検証する（android-contract-19）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingEncapsulationTest {

    private suspend fun TestScope.startPlaying(episode: Episode.Playable): Pair<PodcastViewModel, PlaybackCoordinator> {
        val lookup = FakeEpisodeLookup().also { it.register(episode) }
        val apiClient = FakePodcastApiClient(onFetchPodcast = { episode }, onUpdatePlaybackPosition = { _, _ -> episode })
        val offlineLibrary = OfflineLibrary(
            AudioCacheManager(FakeFileSystem(), baseDir = "/cache"),
            apiClient,
            lookup,
            { null },
            StandardTestDispatcher(testScheduler),
        )
        val dispatcher = StandardTestDispatcher(testScheduler)
        val position = newPositionWiring(apiClient, { null }, dispatcher)
        val coordinator = PlaybackCoordinator(
            podcastApi = apiClient,
            playerController = FakePlayerController(),
            offlineLibrary = offlineLibrary,
            networkMonitor = StubNetworkMonitor(initialIsOnline = true),
            preferencesStore = InMemoryPreferencesStore(),
            streakQuery = null,
            dispatcher = dispatcher,
            currentSubject = { null },
            episodeLookup = lookup,
            positionCommands = position.commands,
            positionQueries = position.queries,
        )
        val viewModel = PodcastViewModel(
            learningCommands = testLearningCommands(FakeLearningApi(), backgroundScope, dispatcher),
            coordinator = coordinator,
            catalog = EpisodeCatalog(apiClient, dispatcher) { offlineLibrary.syncDownloadedState(it) },
            offlineLibrary = offlineLibrary,
            dispatcher = dispatcher,
        )
        viewModel.playNow(episode.id)
        return viewModel to coordinator
    }

    /** 書き換えを試みる。読み取り専用なら [UnsupportedOperationException] で弾かれるので握って次へ進む。 */
    private fun <T> attemptWrite(list: List<T>?, extra: T) {
        @Suppress("UNCHECKED_CAST")
        val mutable = list as MutableList<T>
        try { mutable.add(extra) } catch (_: UnsupportedOperationException) { /* 期待どおり */ }
        try { mutable.clear() } catch (_: UnsupportedOperationException) { /* 期待どおり */ }
    }

    /** 書き換えの試みの前後で、nowPlaying の値も session の中の Episode の値も変わらない。 */
    private suspend fun <T> TestScope.assertWriteIsRejected(
        select: (NowPlaying) -> List<T>?,
        selectFromEpisode: (Episode.Playable) -> List<T>?,
        extra: T,
    ) {
        val episode = playableWithContent("pA")
        val (viewModel, coordinator) = startPlaying(episode)
        val before = viewModel.nowPlaying.value
        assertNotNull(before)
        val snapshot = select(before!!)!!.toList()
        assertTrue("空 list への寄せでは書き換えの検査にならない", snapshot.isNotEmpty())
        assertEquals(selectFromEpisode(episode), select(before))

        attemptWrite(select(before), extra)

        assertEquals(snapshot, select(viewModel.nowPlaying.value!!))
        assertEquals(snapshot, selectFromEpisode((coordinator.session.value as PlaybackSession.Starting).episode))
        viewModel.stopForSubjectLeave()
    }

    @Test
    fun `android-check-06 nowPlaying の segments を書き換えようとしても次の値と session は変わらない`() = runTest {
        assertWriteIsRejected({ it.segments }, { it.transcript }, EpisodeTranscriptSegment("X", "injected", null))
    }

    @Test
    fun `android-check-06 nowPlaying の vocabulary を書き換えようとしても次の値と session は変わらない`() = runTest {
        assertWriteIsRejected({ it.vocabulary }, { it.glossary }, EpisodeGlossaryEntry("injected", "x", "x"))
    }

    @Test
    fun `android-check-06 nowPlaying の quiz を書き換えようとしても次の値と session は変わらない`() = runTest {
        assertWriteIsRejected({ it.quiz }, { it.quiz }, EpisodeQuizQuestion("injected", listOf("x")))
    }

    @Test
    fun `android-test-19 android-contract-19 旧い公開面は PodcastViewModel と PlayerController に無い`() {
        // verifies: android-contract-19
        // play は private 化の対象。完全一致の集合で調べる（playNow・playNext が public で残るため部分一致は不可）。
        val names = PodcastViewModel::class.java.methods.map { it.name }.toSet()
        assertFalse("getCurrent" + "Podcast" in names)
        assertFalse("stop" + "Playback" in names)
        assertFalse("play" in names)

        val playerNames = PlayerController::class.java.methods.map { it.name }.toSet()
        assertFalse("getOnPlayback" + "Completed" in playerNames)
        assertFalse("setOnPlayback" + "Completed" in playerNames)
    }

    /** 画面のソース（各 context の `ui/` と `MainActivity.kt`・`AppScaffold.kt`）。ファイル名 → 本文。 */
    private fun screenSources(): Map<String, String> {
        val root = listOf(
            File("app/src/main/java/com/rioikeda/newslisten"),
            File("src/main/java/com/rioikeda/newslisten"),
        ).firstOrNull { it.isDirectory } ?: error("走査ルートが見つからない（cwd=${File(".").canonicalPath}）")
        val inUi = root.listFiles().orEmpty()
            .map { File(it, "ui") }
            .flatMap { ui -> ui.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        val entries = listOf("MainActivity.kt", "AppScaffold.kt").map { File(root, it) }
        return (inUi + entries.filter { it.isFile }).associate { it.name to it.readText() }
    }

    /** 画面が持ってはいけない語（再生の中の型と旧い名前）を含むファイルと語を返す。コメントの言及も数える。 */
    private fun screenReferenceViolations(sources: Map<String, String>): List<String> {
        // 旧い名前は、この名前の残りを探す全文検索に当たらないように分けて書く。
        val forbidden = listOf("PlaybackSession", "PlaybackQueue", "current" + "Podcast")
        return sources.flatMap { (name, code) ->
            forbidden.filter { Regex("""\b$it\b""").containsMatchIn(code) }.map { "$name: $it" }
        }
    }

    @Test
    fun `android-contract-19 画面はセッションとキューの型と旧い現在のpodcastの名前を参照せず再生中をnowPlayingから読む`() {
        val sources = screenSources()
        for (required in listOf("QueueSheet.kt", "MainActivity.kt", "AppScaffold.kt")) {
            assertTrue("$required が画面の走査の対象に無い（vacuous pass ガード）", required in sources)
        }

        assertEquals(emptyList<String>(), screenReferenceViolations(sources))
        assertTrue("QueueSheet が nowPlaying を読んでいない", sources.getValue("QueueSheet.kt").contains(".nowPlaying"))
    }

    @Test
    fun `android-contract-19 画面の検査は禁止の語を含む文字列を落とし正しい形を通す`() {
        val ok = mapOf("Screen.kt" to "val nowPlaying by viewModel.nowPlaying.collectAsState()")
        assertEquals(emptyList<String>(), screenReferenceViolations(ok))

        for (word in listOf("PlaybackSession", "PlaybackQueue", "current" + "Podcast")) {
            val bad = mapOf("Screen.kt" to "val value = viewModel.$word")
            assertEquals(listOf("Screen.kt: $word"), screenReferenceViolations(bad))
        }
    }

    /**
     * `QueueSheet` の「再生中」の区画が `QueueView.nowPlaying` だけで出し分けられていないときの違反を返す。
     * 条件の式は行単位で読む（入れ子の括弧で切れる正規表現を避ける）。取り出せない形は通さず違反にする。
     */
    private fun nowPlayingSectionViolations(source: String): List<String> {
        val lines = source.lines().map { it.trim() }
        val violations = mutableListOf<String>()
        if (lines.any { ("viewModel" + ".nowPlaying") in it }) violations += "ViewModel の nowPlaying を読んでいる"

        val title = lines.indexOfFirst { "queue_section_now_playing" in it }
        val condition = lines.take(title.coerceAtLeast(0))
            .lastOrNull { it.startsWith("if (") && it.endsWith(") {") }
            ?.removePrefix("if (")?.removeSuffix(") {")
        if (condition == null) return violations + "区画の条件を取り出せない"

        val bound = lines.firstNotNullOfOrNull {
            Regex("""val (\w+) = queueView\.nowPlaying""").matchEntire(it)?.groupValues?.get(1)
        }
        val allowed = listOfNotNull(bound, "queueView.nowPlaying").map { "$it != null" }
        if (condition !in allowed) violations += "区画の条件が QueueView.nowPlaying だけでない: $condition"

        val row = lines.withIndex()
            .indexOfFirst { (index, line) -> index > title && "QueueRow(entry = ${bound})" in line }
        if (row < 0) violations += "区画に再生中の行が無い"
        val upNext = lines.indexOfFirst { "queue_section_up_next" in it }
        if (upNext < 0 || upNext < row) violations += "待機列の区画が再生中の区画の後に無い"
        return violations
    }

    @Test
    fun `android-contract-19 QueueSheetの再生中の区画の条件はQueueViewのnowPlayingだけで決まりviewModelのnowPlayingを読まない`() {
        assertEquals(emptyList<String>(), nowPlayingSectionViolations(screenSources().getValue("QueueSheet.kt")))
    }

    @Test
    fun `android-contract-19 再生中の区画の検査は両方を並べた条件とviewModelの読みと取り出せない形と行の欠落と並びの入れ替えを落とし正しい形を通す`() {
        val bind = "val current = queueView.nowPlaying"
        val condition = "if (current != null) {"
        val title = "text = stringResource(R.string.queue_section_now_playing),"
        val row = "QueueRow(entry = current)"
        val upNext = "text = stringResource(R.string.queue_section_up_next),"
        fun check(vararg lines: String) = nowPlayingSectionViolations(lines.joinToString("\n"))

        assertEquals(emptyList<String>(), check(bind, condition, title, row, upNext))

        val both = "nowPlaying != null && current != null"
        assertEquals(
            listOf("区画の条件が QueueView.nowPlaying だけでない: $both"),
            check(bind, "if ($both) {", title, row, upNext),
        )
        val viewModelRead = "val nowPlaying by viewModel" + ".nowPlaying.collectAsState()"
        assertEquals(listOf("ViewModel の nowPlaying を読んでいる"), check(viewModelRead, bind, condition, title, row, upNext))
        assertEquals(listOf("区画の条件を取り出せない"), check(bind, title, row, upNext))
        assertEquals(listOf("区画に再生中の行が無い"), check(bind, condition, title, upNext))
        assertEquals(listOf("待機列の区画が再生中の区画の後に無い"), check(bind, upNext, condition, title, row))
    }
}
