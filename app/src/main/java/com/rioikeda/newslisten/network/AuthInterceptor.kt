package com.rioikeda.newslisten.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * バックエンド API 呼び出しに `X-API-Key` / `Authorization: Bearer` を付与する Interceptor。
 *
 * 正本: ios/NewsListenApp/NewsListenApp/Networking/APIClient.swift:415-423（buildRequest）のミラー。
 * iOS は downloadAudio を buildRequest の外側で組み立てる構造分離によってヘッダ非付与を実現するが、
 * Android は単一の [okhttp3.OkHttpClient] にグローバル Interceptor を挟む構成を採るため、
 * リクエスト URL の host が [apiBaseUrl] の host と一致する場合のみヘッダを付与する
 * 実行時判定に置き換える（署名付き外部 URL への誤付与を防ぐ）。
 *
 * 要求が既に `Authorization` を明示しているときは、[tokenProvider] を呼ばず、上書きせず、失効通知もしない。
 * トークン破棄の後に送る logout が、再ログインした新しいセッションのトークンで上書きされ、新しいセッションを
 * 破棄してしまうのを防ぐ（android-dec-53）。`X-API-Key` の付与は従来どおり。
 *
 * login の要求（[ApiEndpoint.Login]）にも保存トークンを付けず、失効通知もしない。login の 401 は入力した
 * 資格情報の誤りで、保存中のセッションの失効ではない（android-contract-23・android-dec-151）。
 *
 * @param apiBaseUrl バックエンド API のベース URL。この host と一致するリクエストのみ対象。
 * @param apiKey `X-API-Key` ヘッダに付与する API キー（ゲートウェイ認証）。
 * @param onUnauthorized 失効通知（android-slice-auth-01・android-contract-13）。三点一致かつ `Authorization` ヘッダを
 *   付与した（送信時点で [tokenProvider] が非 null だった）リクエストが 401 を受けたときのみ、
 *   送信時に付与したトークンを添えて 1 回呼ぶ。応答受信後に [tokenProvider] を再評価しない
 *   （送信直後に再ログインが起きても、通知するトークンは送信時点の値のまま固定する）。
 *   `auth/` は import しない（層の依存方向を守るため関数注入にする）。
 * @param tokenProvider セッショントークンを都度取得する関数。`null` を返す間は未ログイン扱いで
 *   `Authorization` ヘッダを付与しない（SessionStore 実装はフェーズ3）。
 */
class AuthInterceptor(
    private val apiBaseUrl: HttpUrl,
    private val apiKey: String,
    private val onUnauthorized: (attachedToken: String) -> Unit = {},
    private val tokenProvider: () -> String?,
) : Interceptor {
    // 要求の URL を組む側（OkHttpApiClient）と同じ合成にして、base URL が path を持つ形でも一致させる。
    private val loginPath = apiBaseUrl.newBuilder()
        .addPathSegments(ApiEndpoint.Login.path.removePrefix("/"))
        .build()
        .encodedPath

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        // scheme・host・port の三点一致で判定する。単なる host 比較では
        // 異なるスキーム・ポートの URL にヘッダが付与されてしまう。
        if (original.url.scheme != apiBaseUrl.scheme ||
            original.url.host != apiBaseUrl.host ||
            original.url.port != apiBaseUrl.port
        ) {
            return chain.proceed(original)
        }
        val builder = original.newBuilder().header("X-API-Key", apiKey)
        // 送信時点のトークンを固定して保持する。応答後に再評価すると、応答を待つ間に
        // 差し替わった新しいトークンを誤って失効通知してしまう（android-contract-13 no_reevaluation）。
        val sendsWithoutStoredToken =
            original.header("Authorization") != null || original.url.encodedPath == loginPath
        val attachedToken = if (sendsWithoutStoredToken) null else tokenProvider()
        attachedToken?.let { token -> builder.header("Authorization", "Bearer $token") }
        val response = chain.proceed(builder.build())
        if (attachedToken != null && response.code == 401) {
            onUnauthorized(attachedToken)
        }
        return response
    }
}
