package com.rioikeda.newslisten.network

import com.rioikeda.newslisten.auth.app.AuthSession
import com.rioikeda.newslisten.auth.domain.AuthState
import com.rioikeda.newslisten.auth.domain.LoginOutcome
import com.rioikeda.newslisten.auth.domain.Subject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * [AuthInterceptor] から [AuthSession] までを `di/AppContainer` と同じ向き先でつなぎ、401 が認証状態へ届く範囲を観測する。
 * base URL に path を持たせるのは、login の見分けが path の合成まで正しいことを同じ入口で確かめるため。
 */
class AuthInterceptorLoginTest {

    private val server = MockWebServer()
    private val sessionStore = InMemorySessionStore("token-a")
    private val notifiedTokens = mutableListOf<String>()
    private val leftSubjects = mutableListOf<Subject>()
    private lateinit var session: AuthSession

    @Before
    fun setUp() {
        server.start()
        val baseUrl = server.url("/api")
        val okHttpClient = OkHttpClient.Builder()
            .addInterceptor(
                AuthInterceptor(
                    apiBaseUrl = baseUrl,
                    apiKey = "test-api-key",
                    onUnauthorized = { attachedToken ->
                        notifiedTokens += attachedToken
                        session.onUnauthorized(attachedToken)
                    },
                    tokenProvider = { sessionStore.load() },
                )
            )
            .build()
        session = AuthSession(
            authApi = AuthApiAdapter(OkHttpApiClient(baseUrl, okHttpClient)),
            sessionStore = sessionStore,
            dispatcher = Dispatchers.Unconfined,
            onSubjectLeave = { leftSubjects += it },
            onSessionRestored = {},
            onAuthenticated = {},
            onSubjectResolved = {},
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** A で認証済みにして、その状態を返す。サーバーが受けた要求の 1 件目はこの `me` になる。 */
    private suspend fun givenAuthenticatedAsA(): AuthState {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"username":"a","role":"member","display_name":"A","user_id":"A"}""")
        )
        session.refreshAuth()
        val authenticated = session.authState.value
        assertEquals("A", session.currentSubjectId())
        assertEquals("token-a", sessionStore.load())
        return authenticated
    }

    @Test
    fun `android-contract-23 android-contract-13 認証済みで保存トークンがあるときloginが401を受けても資格情報の誤りになり認証とトークンが残り離脱しない`() = runTest {
        val authenticatedAsA = givenAuthenticatedAsA()
        server.enqueue(MockResponse().setResponseCode(401))

        val outcome = session.login("other", "wrong")

        assertEquals(LoginOutcome.InvalidCredentials, outcome)
        assertEquals(authenticatedAsA, session.authState.value)
        assertEquals("token-a", sessionStore.load())
        assertEquals("離脱を起動した", emptyList<Subject>(), leftSubjects)
        assertEquals("失効を通知した", emptyList<String>(), notifiedTokens)
        server.takeRequest()
        val login = server.takeRequest()
        assertEquals("/api/auth/login", login.path)
        assertNull("login の要求に保存トークンが付いた", login.getHeader("Authorization"))
        assertEquals("test-api-key", login.getHeader("X-API-Key"))
    }

    @Test
    fun `android-contract-13 同じ結線でlogin以外のmeの401は付けたトークンで失効を通知する`() = runTest {
        givenAuthenticatedAsA()
        server.enqueue(MockResponse().setResponseCode(401))

        session.refreshAuth()

        server.takeRequest()
        assertEquals("Bearer token-a", server.takeRequest().getHeader("Authorization"))
        // 下の 3 つは refreshAuth の 401 の分岐だけでも成り立つ。インターセプタからの通知はこの記録で見分ける。
        assertEquals(listOf("token-a"), notifiedTokens)
        assertNull(sessionStore.load())
        assertEquals(AuthState.Unauthenticated, session.authState.value)
        assertEquals(listOf("A"), leftSubjects.map { it.userId })
    }
}
