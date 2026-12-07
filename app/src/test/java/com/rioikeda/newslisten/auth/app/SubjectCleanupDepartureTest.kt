package com.rioikeda.newslisten.auth.app

import com.rioikeda.newslisten.auth.FakeApiClient
import com.rioikeda.newslisten.auth.domain.AuthState
import com.rioikeda.newslisten.auth.domain.IssuedSession
import com.rioikeda.newslisten.auth.domain.LoginOutcome
import com.rioikeda.newslisten.core.ApiException
import com.rioikeda.newslisten.core.Difficulty
import com.rioikeda.newslisten.core.PlaybackSpeed
import com.rioikeda.newslisten.model.LoginResponse
import com.rioikeda.newslisten.model.PreferencesResponse
import com.rioikeda.newslisten.model.UserResponse
import com.rioikeda.newslisten.network.AudioCacheManager
import com.rioikeda.newslisten.network.AuthApiAdapter
import com.rioikeda.newslisten.network.InMemorySessionStore
import com.rioikeda.newslisten.network.JavaFileSystem
import com.rioikeda.newslisten.network.PreferencesApiAdapter
import com.rioikeda.newslisten.network.StubNetworkMonitor
import com.rioikeda.newslisten.network.toAccountUser
import com.rioikeda.newslisten.notification.FakeDeviceTokenApi
import com.rioikeda.newslisten.notification.FakeNotificationPermission
import com.rioikeda.newslisten.notification.FakePushTokenSource
import com.rioikeda.newslisten.notification.app.FcmTokenRegistrar
import com.rioikeda.newslisten.podcast.FakeEpisodeLookup
import com.rioikeda.newslisten.podcast.FakePlayerController
import com.rioikeda.newslisten.podcast.FakePodcastApiClient
import com.rioikeda.newslisten.podcast.app.AudioStore
import com.rioikeda.newslisten.podcast.app.FakePositionStore
import com.rioikeda.newslisten.podcast.app.OfflineLibrary
import com.rioikeda.newslisten.podcast.app.PlaybackCoordinator
import com.rioikeda.newslisten.podcast.app.PositionCommands
import com.rioikeda.newslisten.podcast.app.PositionQueries
import com.rioikeda.newslisten.podcast.app.PositionStore
import com.rioikeda.newslisten.podcast.app.TestClock
import com.rioikeda.newslisten.podcast.app.positionEpisode
import com.rioikeda.newslisten.podcast.domain.PlaybackSession
import com.rioikeda.newslisten.podcast.domain.PlaybackState
import com.rioikeda.newslisten.podcast.domain.PositionRecord
import com.rioikeda.newslisten.preferences.InMemoryPreferencesStore
import com.rioikeda.newslisten.preferences.app.PreferencesSync
import com.rioikeda.newslisten.preferences.domain.ArticleOpenMode
import com.rioikeda.newslisten.preferences.domain.TimeFormat
import com.rioikeda.newslisten.preferences.domain.WeeklyGoal
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 主体の離脱（logout・失効・直接交代）の事後条件と、主体の確定からの回収を、`di/AppContainer` と同じ向き先の実物でつないで観測する。
 * 差し替えるのは port の向こうだけ。音声の保存先は、ディレクトリそのものの有無を見るために実ファイルを使う。
 *
 * 進めるのは `runCurrent()` だけにする: 再生中の位置同期は周期の timer で、仮想時間を流しきると終わらない。
 * 同じ理由で、再生を組むテストは失敗しても `finally` で再生を止める（`runTest` は本体の後に残りの task を流す）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubjectCleanupDepartureTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("subject-departure-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    /** 後始末が呼んだ主体の削除を記録して、中身は実物へ委ねる。直接交代では回収も同じ実体を消すので、呼出で区別する。 */
    private class RecordingAudioStore(private val delegate: AudioStore) : AudioStore by delegate {
        val removeSubjectCalls = mutableListOf<String>()
        val reclaimCalls = mutableListOf<String?>()

        override fun removeSubject(subject: String) {
            removeSubjectCalls += subject
            delegate.removeSubject(subject)
        }

        override fun reclaim(currentSubject: String?) {
            reclaimCalls += currentSubject
            delegate.reclaim(currentSubject)
        }
    }

    private class RecordingPositionStore(private val delegate: PositionStore) : PositionStore by delegate {
        val removeSubjectCalls = mutableListOf<String>()

        override suspend fun removeSubject(subjectId: String) {
            removeSubjectCalls += subjectId
            delegate.removeSubject(subjectId)
        }
    }

    /** 端末の保存領域。次の起動は同じ値の上に組み直す。 */
    private class Device(token: String?) {
        val sessionStore = InMemorySessionStore(token)
        val positions = FakePositionStore()
        val preferences = InMemoryPreferencesStore(
            initialArticleOpenMode = ArticleOpenMode.EXTERNAL,
            initialTimeFormat = TimeFormat.RELATIVE,
            initialSfxEnabled = false,
            initialHapticsEnabled = false,
            initialSeenAchievementIds = setOf("x"),
        )
    }

    /** 1 回の起動で組むもの。 */
    private class Launch(
        val session: AuthSession,
        val coordinator: PlaybackCoordinator,
        val audio: AudioCacheManager,
        val audioStore: RecordingAudioStore,
        val positionStore: RecordingPositionStore,
        val player: FakePlayerController,
        val podcastApi: FakePodcastApiClient,
        val deviceTokenApi: FakeDeviceTokenApi,
        val serverLogoutTokens: List<String>,
        val fcmTokenRegistrar: FcmTokenRegistrar,
    )

    private fun user(userId: String?) =
        UserResponse(username = "u", role = "member", displayName = "U", userId = userId)

    private suspend fun TestScope.launchApp(
        device: Device,
        onMe: suspend () -> UserResponse,
        onLogin: suspend (String, String) -> LoginResponse = { _, _ -> error("login is not stubbed") },
    ): Launch {
        // 認証の側は呼出元と同じ dispatcher、資産の側は別の 1 つにする。後始末の手順は資産の側が進むまで走らない。
        val authDispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        val assetDispatcher = StandardTestDispatcher(testScheduler)

        val serverLogoutTokens = mutableListOf<String>()
        val apiClient = FakeApiClient(
            onLogin = onLogin,
            onLogout = { serverLogoutTokens += it },
            onMe = onMe,
            onFetchPreferences = {
                PreferencesResponse("ielts_7", 1.5, true, 5, weeklyGoalEpisodes = 7)
            },
        )
        val podcastApi = FakePodcastApiClient(
            onFetchPodcast = { positionEpisode(it) },
            onUpdatePlaybackPosition = { id, _ -> positionEpisode(id) },
        )
        val audio = AudioCacheManager(JavaFileSystem(), tempDir.path)
        val audioStore = RecordingAudioStore(audio)
        val positionStore = RecordingPositionStore(device.positions)
        val player = FakePlayerController()
        val lookup = FakeEpisodeLookup().apply { register(positionEpisode("p1"), positionEpisode("p2")) }
        val deviceTokenApi = FakeDeviceTokenApi()

        lateinit var session: AuthSession
        val currentSubject: () -> String? = { session.currentSubjectId() }

        val offlineLibrary = OfflineLibrary(audioStore, podcastApi, lookup, currentSubject, assetDispatcher)
        val positionCommands = PositionCommands(
            podcastApi,
            positionStore,
            TestClock(Instant.parse("2026-11-16T00:00:00Z")),
            currentSubject,
            assetDispatcher,
        )
        val preferencesSync = PreferencesSync(
            PreferencesApiAdapter(apiClient),
            device.preferences,
            currentSubject,
            backgroundScope,
        )
        val fcmTokenRegistrar =
            FcmTokenRegistrar(deviceTokenApi, FakePushTokenSource(), FakeNotificationPermission(), authDispatcher)
        val coordinator = PlaybackCoordinator(
            podcastApi = podcastApi,
            playerController = player,
            offlineLibrary = offlineLibrary,
            networkMonitor = StubNetworkMonitor(initialIsOnline = true),
            preferencesStore = device.preferences,
            streakQuery = null,
            dispatcher = assetDispatcher,
            currentSubject = currentSubject,
            episodeLookup = lookup,
            positionCommands = positionCommands,
            positionQueries = PositionQueries(positionStore),
        )
        val cleanup = SubjectCleanup(
            stopPlayback = { coordinator.stopForSubjectLeave() },
            cancelDownloads = { offlineLibrary.cancelDownloads(it) },
            removeAudio = { offlineLibrary.removeSubject(it) },
            discardPositions = { positionCommands.discardSubject(it) },
            clearPreferences = { preferencesSync.clearSubjectScoped() },
            resetFcm = { fcmTokenRegistrar.onLogout() },
            scope = CoroutineScope(SupervisorJob() + assetDispatcher),
        )
        session = AuthSession(
            authApi = AuthApiAdapter(apiClient),
            sessionStore = device.sessionStore,
            dispatcher = authDispatcher,
            onSubjectLeave = cleanup::start,
            onSessionRestored = { preferencesSync.syncFromServer() },
            onAuthenticated = { fcmTokenRegistrar.onAuthenticated() },
            onSubjectResolved = { subject ->
                reclaimForResolvedSubject(
                    subject,
                    reclaimAudio = { offlineLibrary.reclaim(it) },
                    resolvePositions = { positionCommands.onSubjectResolved(it) },
                )
            },
        )
        return Launch(
            session, coordinator, audio, audioStore, positionStore, player, podcastApi, deviceTokenApi, serverLogoutTokens,
            fcmTokenRegistrar,
        )
    }

    private val aUnsent = PositionRecord("A", "p1", 10.0, Instant.parse("2026-11-15T00:00:00Z"), unsent = true)
    private val aSent = PositionRecord("A", "p2", 20.0, Instant.parse("2026-11-15T00:00:00Z"), unsent = false)
    private val bSent = PositionRecord("B", "p1", 30.0, Instant.parse("2026-11-15T00:00:00Z"), unsent = false)

    private fun cachedSubjects(): Set<String> =
        File(tempDir, "audio").listFiles { file -> file.isDirectory }.orEmpty().map { it.name }.toSet()

    /** 離脱の前に控える値。 */
    private class Snapshot(val stopCalls: Int, val positionSends: Int, val tokenRegistrations: Int)

    private fun Launch.snapshot() =
        Snapshot(player.stopCallCount, podcastApi.updatePlaybackPositionCalls.size, deviceTokenApi.registerCalls.size)

    /** A で確定し、A と B の資産を置いて、A の音声を再生している状態にする。 */
    private suspend fun TestScope.givenAPlaying(app: Launch, device: Device): Snapshot {
        app.session.refreshAuth()
        // 確定が積んだ位置の回収と再送を先に流す。後に置くと、下で置く記録が回収される。
        runCurrent()
        assertTrue(app.audio.save("A", "p1", byteArrayOf(1)))
        assertTrue(app.audio.save("B", "p9", byteArrayOf(9)))
        listOf(aUnsent, aSent, bSent).forEach(device.positions::seed)

        assertEquals(listOf(aUnsent, aSent, bSent), device.positions.all())
        assertTrue(app.audio.isCached("A", "p1"))
        assertTrue(app.audio.isCached("B", "p9"))
        assertEquals(setOf("A", "B"), cachedSubjects())
        assertSubjectScopedPreferencesAreSet(device)
        assertDevicePreferencesKept(device)

        app.coordinator.playNow("p1")
        app.coordinator.addToQueue("p2")
        app.player.setState(PlaybackState.Playing(0.0, 600.0))
        runCurrent()

        assertTrue(app.coordinator.session.value is PlaybackSession.Active)
        assertEquals(1, app.coordinator.queueView.value.upNextCount)
        assertEquals(aUnsent, device.positions.recordOf("A", "p1"))
        return app.snapshot()
    }

    private fun assertSubjectScopedPreferencesAreSet(device: Device) {
        assertEquals(Difficulty.fromCode("ielts_7"), device.preferences.defaultDifficulty.value)
        assertEquals(PlaybackSpeed.of(1.5), device.preferences.defaultPlaybackSpeed.value)
        assertEquals(WeeklyGoal.of(7), device.preferences.weeklyGoalEpisodes.value)
        assertEquals(setOf("x"), device.preferences.seenAchievementIds.value)
    }

    private fun assertSubjectScopedPreferencesCleared(device: Device) {
        assertEquals(Difficulty.DEFAULT, device.preferences.defaultDifficulty.value)
        assertEquals(PlaybackSpeed.DEFAULT, device.preferences.defaultPlaybackSpeed.value)
        assertEquals(WeeklyGoal.DEFAULT, device.preferences.weeklyGoalEpisodes.value)
        assertEquals(emptySet<String>(), device.preferences.seenAchievementIds.value)
    }

    private fun assertDevicePreferencesKept(device: Device) {
        assertEquals(ArticleOpenMode.EXTERNAL, device.preferences.articleOpenMode.value)
        assertEquals(TimeFormat.RELATIVE, device.preferences.timeFormat.value)
        assertFalse(device.preferences.sfxEnabled.value)
        assertFalse(device.preferences.hapticsEnabled.value)
    }

    /** 離脱の操作が戻った時点では、後始末はまだ走っておらず、A の資産が残っている。 */
    private fun assertAssetsStillThere(app: Launch, device: Device, before: Snapshot) {
        assertTrue("A の音声が後始末の完了より前に消えた", app.audio.isCached("A", "p1"))
        assertEquals("後始末の完了より前に player が止まった", before.stopCalls, app.player.stopCallCount)
        assertTrue(app.coordinator.session.value is PlaybackSession.Active)
        assertEquals(aUnsent, device.positions.recordOf("A", "p1"))
    }

    /** 後始末の完了後に A の資産が無く、端末の設定と B の資産が残る。 */
    private fun assertASubjectGone(app: Launch, device: Device, before: Snapshot) {
        // 再生停止を最初に見る: 後始末が起きない実装は、ここで落ちる。
        assertTrue("player が止まっていない", app.player.stopCallCount > before.stopCalls)
        assertEquals(PlaybackSession.NothingPlaying, app.coordinator.session.value)
        assertNull(app.coordinator.nowPlaying.value)
        assertNull(app.coordinator.queueView.value.nowPlaying)
        assertEquals(0, app.coordinator.queueView.value.upNextCount)
        assertFalse(app.audio.isCached("A", "p1"))
        assertEquals("音声のディレクトリの一覧", setOf("B"), cachedSubjects())
        assertTrue(app.audio.isCached("B", "p9"))
        assertSubjectScopedPreferencesCleared(device)
        assertDevicePreferencesKept(device)
        assertEquals("位置の記録は B の分だけが残る", listOf(bSent), device.positions.all())
    }

    private fun assertNothingSent(app: Launch, before: Snapshot) {
        assertEquals("離脱で位置を送った", before.positionSends, app.podcastApi.updatePlaybackPositionCalls.size)
        assertEquals("離脱でデバイストークンの API を呼んだ", before.tokenRegistrations, app.deviceTokenApi.registerCalls.size)
    }

    @Test
    fun `shared-leave-01 shared-leave-11 android-contract-14 logoutは後始末を待たず未認証になり完了でAの資産だけが消える`() = runTest {
        val device = Device(token = "token-a")
        val app = launchApp(device, onMe = { user("A") })
        try {
            val before = givenAPlaying(app, device)

            app.session.logout()

            assertEquals(AuthState.Unauthenticated, app.session.authState.value)
            assertAssetsStillThere(app, device, before)

            runCurrent()

            assertASubjectGone(app, device, before)
            assertNothingSent(app, before)
            assertNull(device.sessionStore.load())
            assertEquals(listOf("token-a"), app.serverLogoutTokens)

            assertEquals("前提: 認証の確立でトークンを登録している", 1, before.tokenRegistrations)
            app.fcmTokenRegistrar.onNewToken("fcm-token-2")
            assertEquals("離脱の後の onNewToken が登録した", before.tokenRegistrations, app.deviceTokenApi.registerCalls.size)
        } finally {
            app.coordinator.stopForSubjectLeave()
        }
    }

    @Test
    fun `shared-leave-02 android-contract-14 失効の通知は後始末を待たず未認証になり完了でAの資産だけが消える`() = runTest {
        val device = Device(token = "token-a")
        val app = launchApp(device, onMe = { user("A") })
        try {
            val before = givenAPlaying(app, device)

            app.session.onUnauthorized("token-a")

            assertEquals(AuthState.Unauthenticated, app.session.authState.value)
            assertNull(device.sessionStore.load())
            assertAssetsStillThere(app, device, before)

            runCurrent()

            assertASubjectGone(app, device, before)
            assertNothingSent(app, before)
            assertNull(device.sessionStore.load())
            assertEquals(emptyList<String>(), app.serverLogoutTokens)
        } finally {
            app.coordinator.stopForSubjectLeave()
        }
    }

    @Test
    fun `shared-leave-07 shared-leave-11 別主体のloginは後始末を待たずに確立し完了でAの資産だけが消える`() = runTest {
        val device = Device(token = "token-a")
        val app = launchApp(
            device,
            onMe = { user("A") },
            onLogin = { _, _ -> LoginResponse(token = "token-b", user = user("B")) },
        )
        try {
            val before = givenAPlaying(app, device)

            app.session.login("b", "pw")

            val bAuthenticated = AuthState.Authenticated(user("B").toAccountUser())
            assertEquals(bAuthenticated, app.session.authState.value)
            // A の音声と位置の記録はここで見ない: B の確定の回収が、後始末とは別にその場で消す。
            assertEquals("後始末の完了より前に player が止まった", before.stopCalls, app.player.stopCallCount)
            assertTrue(app.coordinator.session.value is PlaybackSession.Active)
            assertSubjectScopedPreferencesAreSet(device)
            assertEquals(emptyList<String>(), app.audioStore.removeSubjectCalls)
            assertEquals(emptyList<String>(), app.positionStore.removeSubjectCalls)

            runCurrent()

            assertASubjectGone(app, device, before)
            assertTrue("後始末が A の音声を削除していない", "A" in app.audioStore.removeSubjectCalls)
            assertTrue("後始末が A の位置の記録を削除していない", "A" in app.positionStore.removeSubjectCalls)
            assertEquals(bAuthenticated, app.session.authState.value)
        } finally {
            app.coordinator.stopForSubjectLeave()
        }
    }

    @Test
    fun `shared-leave-06 離脱の後にAへ書かれた音声は次の起動の確定でディレクトリごと消える`() = runTest {
        val device = Device(token = "token-a")
        val app = launchApp(device, onMe = { user("A") })
        try {
            givenAPlaying(app, device)
            app.session.logout()
            runCurrent()
            // 離脱の後に完了したダウンロードの書込。
            assertTrue(app.audio.save("A", "p2", byteArrayOf(2)))
            device.sessionStore.save("token-b")
            assertEquals(setOf("A", "B"), cachedSubjects())

            val next = launchApp(device, onMe = { user("B") })
            next.session.refreshAuth()
            runCurrent()

            assertEquals("音声のディレクトリの一覧", setOf("B"), cachedSubjects())
            assertTrue(next.audio.isCached("B", "p9"))
        } finally {
            app.coordinator.stopForSubjectLeave()
        }
    }

    /** `user_id` を持たない確定の前提。A と B の音声と位置の記録がある端末で起動する。 */
    private suspend fun TestScope.assertAllAssetsReclaimedFor(userId: String?) {
        val device = Device(token = "token-a")
        val app = launchApp(device, onMe = { user(userId) })
        assertTrue(app.audio.save("A", "p1", byteArrayOf(1)))
        assertTrue(app.audio.save("B", "p9", byteArrayOf(9)))
        listOf(aUnsent, aSent, bSent).forEach(device.positions::seed)
        assertEquals(setOf("A", "B"), cachedSubjects())

        app.session.refreshAuth()
        runCurrent()

        assertTrue(app.session.authState.value is AuthState.Authenticated)
        assertEquals("音声のディレクトリの一覧", emptySet<String>(), cachedSubjects())
        assertEquals(emptyList<PositionRecord>(), device.positions.all())
    }

    @Test
    fun `shared-leave-10 user_idが欠落した確定は全主体の資産を消す`() = runTest {
        assertAllAssetsReclaimedFor(userId = null)
    }

    @Test
    fun `shared-leave-10 user_idの形式が不正な確定は全主体の資産を消す`() = runTest {
        assertAllAssetsReclaimedFor(userId = "bad id!")
    }

    @Test
    fun `shared-leave-13 未確定の間は回収も再送もせず確定の後に今の主体の分だけ再送する`() = runTest {
        val device = Device(token = "token-a")
        var online = false
        val app = launchApp(
            device,
            onMe = { if (online) user("A") else throw ApiException.NetworkError(RuntimeException("offline")) },
        )
        val bUnsent = bSent.copy(unsent = true)
        listOf(aUnsent, bUnsent).forEach(device.positions::seed)
        assertTrue(app.audio.save("B", "p9", byteArrayOf(9)))

        app.session.refreshAuth()
        runCurrent()

        assertEquals(AuthState.Unknown, app.session.authState.value)
        assertEquals("音声のディレクトリの一覧", setOf("B"), cachedSubjects())
        assertEquals(emptyList<Pair<String, Double>>(), app.podcastApi.updatePlaybackPositionCalls)
        assertEquals(listOf(aUnsent, bUnsent), device.positions.all())

        online = true
        app.session.refreshAuth()
        runCurrent()

        assertEquals(listOf("p1" to aUnsent.seconds), app.podcastApi.updatePlaybackPositionCalls)
        assertNull(device.positions.recordOf("B", "p1"))
    }

    /** A と B の音声と位置の記録がある端末で、起動時の解決が一時障害に終わった状態にする。 */
    private suspend fun TestScope.givenUnresolvedWithAssets(app: Launch, device: Device) {
        assertTrue(app.audio.save("A", "p1", byteArrayOf(1)))
        assertTrue(app.audio.save("B", "p9", byteArrayOf(9)))
        listOf(aUnsent, aSent, bSent).forEach(device.positions::seed)

        app.session.refreshAuth()
        runCurrent()

        assertEquals(AuthState.Unknown, app.session.authState.value)
        assertEquals("未確定の間に回収した", emptyList<String?>(), app.audioStore.reclaimCalls)
        assertEquals("音声のディレクトリの一覧", setOf("A", "B"), cachedSubjects())
        assertTrue(app.audio.isCached("A", "p1"))
        assertEquals(listOf(aUnsent, aSent, bSent), device.positions.all())
    }

    private fun assertReclaimedForBOnce(app: Launch, device: Device) {
        assertEquals("回収はちょうど 1 回", listOf("B"), app.audioStore.reclaimCalls)
        assertEquals("音声のディレクトリの一覧", setOf("B"), cachedSubjects())
        assertTrue(app.audio.isCached("B", "p9"))
        assertEquals("位置の記録は B の分だけが残る", listOf(bSent), device.positions.all())
    }

    @Test
    fun `shared-leave-08 未確定の間は回収せずAの資産が残り確定で回収が1回走り確定した主体以外が消える`() = runTest {
        val device = Device(token = "token-a")
        var online = false
        val app = launchApp(
            device,
            onMe = { if (online) user("B") else throw ApiException.NetworkError(RuntimeException("offline")) },
        )
        givenUnresolvedWithAssets(app, device)

        online = true
        app.session.refreshAuth()
        runCurrent()

        assertReclaimedForBOnce(app, device)
    }

    @Test
    fun `shared-leave-08 未確定から未認証に確定したら回収が1回走り全主体の資産が消える`() = runTest {
        val device = Device(token = "token-a")
        var online = false
        val app = launchApp(
            device,
            onMe = {
                if (online) throw ApiException.Unauthorized()
                throw ApiException.NetworkError(RuntimeException("offline"))
            },
        )
        givenUnresolvedWithAssets(app, device)

        online = true
        app.session.refreshAuth()
        runCurrent()

        assertEquals(AuthState.Unauthenticated, app.session.authState.value)
        assertEquals("回収はちょうど 1 回", listOf<String?>(null), app.audioStore.reclaimCalls)
        assertEquals("音声のディレクトリの一覧", emptySet<String>(), cachedSubjects())
        assertEquals(emptyList<PositionRecord>(), device.positions.all())
    }

    @Test
    fun `shared-leave-09 未確定の間のBのloginで回収が1回走りAが消えBが残り以後の再試行と同じ主体のloginで増えない`() = runTest {
        val device = Device(token = "token-a")
        var online = false
        val app = launchApp(
            device,
            onMe = { if (online) user("B") else throw ApiException.NetworkError(RuntimeException("offline")) },
            onLogin = { _, _ -> LoginResponse(token = "token-b", user = user("B")) },
        )
        givenUnresolvedWithAssets(app, device)

        assertEquals(LoginOutcome.Established, app.session.login("b", "pw"))
        runCurrent()

        assertReclaimedForBOnce(app, device)

        // 回収がもう一度走れば消える資産を置き直す。
        assertTrue(app.audio.save("A", "p2", byteArrayOf(2)))
        online = true
        app.session.refreshAuth()
        assertEquals(LoginOutcome.Established, app.session.login("b", "pw"))
        runCurrent()

        assertEquals("確定の後に回収が増えた", listOf("B"), app.audioStore.reclaimCalls)
        assertTrue("確定の後の回収で置き直した音声が消えた", app.audio.isCached("A", "p2"))
    }

    @Test
    fun `shared-leave-09 未確定の間のBのpasskey loginで回収が1回走り以後の再試行で増えない`() = runTest {
        val device = Device(token = "token-a")
        var online = false
        val app = launchApp(
            device,
            onMe = { if (online) user("B") else throw ApiException.NetworkError(RuntimeException("offline")) },
        )
        givenUnresolvedWithAssets(app, device)

        val outcome = app.session.completePasskeyLogin(IssuedSession("token-b", user("B").toAccountUser()))
        runCurrent()

        assertEquals(LoginOutcome.Established, outcome)
        assertReclaimedForBOnce(app, device)

        assertTrue(app.audio.save("A", "p2", byteArrayOf(2)))
        online = true
        app.session.refreshAuth()
        runCurrent()

        assertEquals("確定の後に回収が増えた", listOf("B"), app.audioStore.reclaimCalls)
        assertTrue("確定の後の回収で置き直した音声が消えた", app.audio.isCached("A", "p2"))
    }
}
