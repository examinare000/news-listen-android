package com.rioikeda.newslisten.podcast.domain

import com.rioikeda.newslisten.catalog.domain.Episode
import com.rioikeda.newslisten.model.PodcastResponse
import com.rioikeda.newslisten.network.EpisodeDecoder
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.Active
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.Completed
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.Errored
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.NothingPlaying
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.Starting
import com.rioikeda.newslisten.podcast.domain.PlaybackSession.Stopped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 再生セッション状態機械の遷移表と shared-inv-01 述語の検証。
 *
 * verifies: android-contract-01
 * 正本: docs/design/modules/android/2026-09-16-implementation-spec-playback-auth.md §3.1・§4 android-contract-01。
 * 状態型は PlaybackSession の入れ子（PlaybackState と同じ形）。11 遷移だけが起き、表外は IllegalStateException。
 * 停止（stop）と開始前の失敗（failBeforeStart）は遷移表の外の辺で、分母 11 に数えない（android-rule-playback-02）。
 */
class PlaybackSessionTest {

    private fun podcast(id: String): Episode.Playable = EpisodeDecoder.decode(PodcastResponse(
        id = id,
        type = "daily",
        articleIds = listOf("a1"),
        difficulty = "toeic_600",
        audioUrl = "https://example.com/$id.mp3",
        japaneseIntroText = "intro",
        durationSeconds = 300,
        status = "completed",
        createdAt = "2026-07-01T00:00:00Z",
    )) as Episode.Playable

    private val a = podcast("a")
    private val b = podcast("b")
    private val c = podcast("c")

    @Test
    fun `android-test-01 01 NothingPlaying から start で Starting`() {
        assertEquals(Starting(a, 120.0, 1.5), NothingPlaying.start(a, 120.0, 1.5))
    }

    @Test
    fun `android-test-01 02 Starting から playerStarted で Active に episode と speed を引き継ぐ`() {
        assertEquals(Active(a, 1.25), Starting(a, 0.0, 1.25).playerStarted())
    }

    @Test
    fun `android-test-01 03 Starting から fail で Errored`() {
        assertEquals(
            Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.Player(PlaybackFailureReason.Network)),
            Starting(a, 0.0, 1.0).fail(
                SessionEpisodeRef.Loaded(a),
                SessionErrorReason.Player(PlaybackFailureReason.Network),
            ),
        )
    }

    @Test
    fun `android-test-01 04 Active から playerEnded で Completed`() {
        assertEquals(Completed(a), Active(a, 1.0).playerEnded())
    }

    @Test
    fun `android-test-01 05 Active から fail で Errored`() {
        assertEquals(
            Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.Player(PlaybackFailureReason.Decode)),
            Active(a, 1.0).fail(
                SessionEpisodeRef.Loaded(a),
                SessionErrorReason.Player(PlaybackFailureReason.Decode),
            ),
        )
    }

    @Test
    fun `android-test-01 06 Active から playNow で Starting`() {
        assertEquals(Starting(b, 0.0, 1.0), Active(a, 1.0).playNow(b, 0.0, 1.0))
    }

    @Test
    fun `android-test-01 07 Completed から advance で次のエピソードの Starting`() {
        assertEquals(Starting(b, 30.0, 1.0), Completed(a).advance(b, 30.0, 1.0))
    }

    @Test
    fun `android-test-01 08 Completed から queueExhausted で Stopped が Completed の episode を持つ`() {
        assertEquals(Stopped(a), Completed(a).queueExhausted())
    }

    @Test
    fun `android-test-01 09 Stopped から start で Starting`() {
        assertEquals(Starting(b, 0.0, 1.0), Stopped(a).start(b, 0.0, 1.0))
    }

    @Test
    fun `android-test-01 10 Errored から retry で Starting`() {
        val errored = Errored(SessionEpisodeRef.IdOnly("b"), SessionErrorReason.FetchFailed)
        assertEquals(Starting(b, 0.0, 1.0), errored.retry(b, 0.0, 1.0))
    }

    @Test
    fun `android-test-01 11 Errored から start で Starting`() {
        val errored = Errored(SessionEpisodeRef.IdOnly("b"), SessionErrorReason.SourceUnavailable)
        assertEquals(Starting(c, 0.0, 1.0), errored.start(c, 0.0, 1.0))
    }

    @Test
    fun `android-test-01 X1 Errored から Active への遷移は IllegalStateException`() {
        val errored = Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.NotPlayable)
        assertThrows(IllegalStateException::class.java) { errored.playerStarted() }
    }

    @Test
    fun `android-test-01 X2 Stopped から Completed への遷移は IllegalStateException`() {
        assertThrows(IllegalStateException::class.java) { Stopped(a).playerEnded() }
    }

    @Test
    fun `android-test-01 D Errored は Stopped と別の状態`() {
        val errored: PlaybackSession = Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.NotPlayable)
        val stopped: PlaybackSession = Stopped(a)

        assertTrue(errored !is Stopped)
        assertTrue(stopped !is Errored)
        assertNotEquals(stopped, errored)
    }

    @Test
    fun `android-test-01 遷移は受信側インスタンスを変えない`() {
        val starting = Starting(a, 10.0, 1.0)

        starting.playerStarted()

        assertEquals(Starting(a, 10.0, 1.0), starting)
    }

    // ---- 状態の集合と、状態 × 遷移の全組合せ ----

    // WHY else を置かない: 状態が増えたときに、このテストのコンパイルを落とすため。
    private fun stateName(session: PlaybackSession): String = when (session) {
        is NothingPlaying -> "NothingPlaying"
        is Starting -> "Starting"
        is Active -> "Active"
        is Completed -> "Completed"
        is Stopped -> "Stopped"
        is Errored -> "Errored"
    }

    private val oneOfEachState: List<PlaybackSession> = listOf(
        NothingPlaying,
        Starting(a, 0.0, 1.0),
        Active(a, 1.0),
        Completed(a),
        Stopped(a),
        Errored(SessionEpisodeRef.IdOnly("a"), SessionErrorReason.SourceUnavailable),
    )

    @Test
    fun `android-contract-01 状態は6値だけ`() {
        assertEquals(6, oneOfEachState.size)
        assertEquals(6, oneOfEachState.map(::stateName).toSet().size)
    }

    @Test
    fun `android-contract-01 6状態と8操作の全組合せで11辺だけが遷移し残りはIllegalStateException`() {
        val failure = Errored(SessionEpisodeRef.IdOnly("x"), SessionErrorReason.FetchFailed)
        val operations: Map<String, (PlaybackSession) -> PlaybackSession> = mapOf(
            "start" to { it.start(c, 0.0, 1.0) },
            "retry" to { it.retry(c, 0.0, 1.0) },
            "advance" to { it.advance(c, 0.0, 1.0) },
            "playNow" to { it.playNow(c, 0.0, 1.0) },
            "playerStarted" to { it.playerStarted() },
            "playerEnded" to { it.playerEnded() },
            "fail" to { it.fail(failure.ref, failure.reason) },
            "queueExhausted" to { it.queueExhausted() },
        )
        val started = Starting(c, 0.0, 1.0)
        val edges: Map<Pair<String, String>, PlaybackSession> = mapOf(
            ("NothingPlaying" to "start") to started,
            ("Stopped" to "start") to started,
            ("Errored" to "start") to started,
            ("Errored" to "retry") to started,
            ("Completed" to "advance") to started,
            ("Active" to "playNow") to started,
            ("Starting" to "playerStarted") to Active(a, 1.0),
            ("Active" to "playerEnded") to Completed(a),
            ("Starting" to "fail") to failure,
            ("Active" to "fail") to failure,
            ("Completed" to "queueExhausted") to Stopped(a),
        )

        var transitions = 0
        var rejections = 0
        for (session in oneOfEachState) {
            for ((operationName, operation) in operations) {
                val label = "${stateName(session)} × $operationName"
                val expected = edges[stateName(session) to operationName]
                if (expected != null) {
                    assertEquals(label, expected, operation(session))
                    transitions++
                } else {
                    assertThrows(label, IllegalStateException::class.java) { operation(session) }
                    rejections++
                }
            }
        }

        assertEquals(11, transitions)
        assertEquals(37, rejections)
    }

    // ---- 遷移表の外の辺（shared-dec-10・shared-dec-11・shared-dec-13。分母 11 に数えない） ----

    @Test
    fun `android-rule-playback-02 stop は6状態すべてから NothingPlaying`() {
        val sessions: List<PlaybackSession> = listOf(
            NothingPlaying,
            Starting(a, 0.0, 1.0),
            Active(a, 1.0),
            Completed(a),
            Stopped(a),
            Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.NotPlayable),
        )

        sessions.forEach { session ->
            assertEquals("$session", NothingPlaying, session.stop())
        }
    }

    @Test
    fun `android-rule-playback-02 stop は受信側インスタンスを変えない`() {
        val active = Active(a, 1.5)

        active.stop()

        assertEquals(Active(a, 1.5), active)
    }

    @Test
    fun `android-rule-playback-02 failBeforeStart は NothingPlaying Stopped Completed Errored から Errored`() {
        val expected = Errored(SessionEpisodeRef.IdOnly("x"), SessionErrorReason.FetchFailed)
        val sessions: List<PlaybackSession> = listOf(
            NothingPlaying,
            Stopped(a),
            Completed(a),
            Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.Player(PlaybackFailureReason.Network)),
        )

        sessions.forEach { session ->
            assertEquals("$session", expected, session.failBeforeStart(SessionEpisodeRef.IdOnly("x"), SessionErrorReason.FetchFailed))
        }
    }

    @Test
    fun `android-rule-playback-02 failBeforeStart は reason と ref をそのまま Errored に持つ`() {
        val ref = SessionEpisodeRef.IdOnly("b")

        assertEquals(Errored(ref, SessionErrorReason.SourceUnavailable), Completed(a).failBeforeStart(ref, SessionErrorReason.SourceUnavailable))
        assertEquals(Errored(ref, SessionErrorReason.NotPlayable), NothingPlaying.failBeforeStart(ref, SessionErrorReason.NotPlayable))
    }

    @Test
    fun `android-rule-playback-02 failBeforeStart は Starting と Active からは IllegalStateException`() {
        val ref = SessionEpisodeRef.IdOnly("x")

        assertThrows(IllegalStateException::class.java) {
            Starting(a, 0.0, 1.0).failBeforeStart(ref, SessionErrorReason.FetchFailed)
        }
        assertThrows(IllegalStateException::class.java) {
            Active(a, 1.0).failBeforeStart(ref, SessionErrorReason.FetchFailed)
        }
    }

    // ---- shared-inv-01 述語（shared-session-04 の session 側。共有仕様 shared-session-04 の保留解除は android-slice-playback-03・android-slice-playback-04） ----

    @Test
    fun `shared-session-04 NothingPlaying は queueCurrentId によらず true`() {
        assertTrue(NothingPlaying.satisfiesInvariantP1(null))
        assertTrue(NothingPlaying.satisfiesInvariantP1("a"))
    }

    @Test
    fun `shared-session-04 Starting Active Completed Stopped は episode の id が一致するときだけ true`() {
        val sessions: List<PlaybackSession> = listOf(
            Starting(a, 0.0, 1.0),
            Active(a, 1.0),
            Completed(a),
            Stopped(a),
        )
        sessions.forEach { session ->
            assertTrue("$session / a", session.satisfiesInvariantP1("a"))
            assertFalse("$session / b", session.satisfiesInvariantP1("b"))
        }
    }

    @Test
    fun `shared-session-04 Errored の Loaded は episode の id で判定する`() {
        val errored = Errored(SessionEpisodeRef.Loaded(a), SessionErrorReason.NotPlayable)

        assertTrue(errored.satisfiesInvariantP1("a"))
        assertFalse(errored.satisfiesInvariantP1("b"))
    }

    @Test
    fun `shared-session-04 Errored の IdOnly は id で判定し null は不一致`() {
        val errored = Errored(SessionEpisodeRef.IdOnly("a"), SessionErrorReason.FetchFailed)

        assertTrue(errored.satisfiesInvariantP1("a"))
        assertFalse(errored.satisfiesInvariantP1(null))
    }
}
