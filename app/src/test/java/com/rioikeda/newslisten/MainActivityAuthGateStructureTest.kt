package com.rioikeda.newslisten

import com.rioikeda.newslisten.architecture.ArchitectureScanner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * `MainActivity` の認証の確認中の画面が、直近の失敗があるときだけ失敗の文言と再試行の導線を出すことの構造検査。
 * Compose を描画する依存が無いので、ソースを読む。画面に実際に出ることは実機で確かめる。
 */
class MainActivityAuthGateStructureTest {

    /** [header] に一致する位置の直後の `{ … }` の中身と、閉じ括弧の位置。見つからないか閉じていなければ null。 */
    private fun blockAfter(code: String, header: Regex): Pair<String, Int>? {
        val open = header.find(code)?.range?.last ?: return null
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return code.substring(open + 1, i) to i
            }
        }
        return null
    }

    /** `Unknown` の分岐の欠けを返す。取り出せないときも違反にする。 */
    private fun unknownBranchViolations(source: String): List<String> {
        val code = source.lines()
            .filterNot { it.trimStart().let { line -> line.startsWith("//") || line.startsWith("*") || line.startsWith("/*") } }
            .joinToString("\n")
        val branch = blockAfter(code, Regex("""\bis AuthState\.Unknown\s*->\s*\{"""))?.first
            ?: return listOf("Unknown の分岐を取り出せない")
        val (whenFailed, thenEnd) = blockAfter(branch, Regex("""\bif\s*\(\s*lastFailure\.value\s*!=\s*null\s*\)\s*\{"""))
            ?: return listOf("直近の失敗があるときの分岐を取り出せない")
        val otherwise = blockAfter(branch.substring(thenEnd + 1), Regex("""^\s*else\s*\{"""))?.first
            ?: return listOf("直近の失敗が無いときの分岐を取り出せない")

        val violations = mutableListOf<String>()
        if ("auth_check_failed_message" !in whenFailed) violations += "失敗の文言が無い"
        if (!Regex("""\bonClick\s*=\s*\{\s*authViewModel\.retryRefreshAuth\(\)\s*\}""").containsMatchIn(whenFailed)) {
            violations += "ボタンが retryRefreshAuth() を呼ばない"
        }
        if ("retryRefreshAuth" in otherwise || "auth_check_failed_message" in otherwise) {
            violations += "失敗が無いときにも失敗の表示か再試行がある"
        }
        if ("loading_auth" !in otherwise) violations += "失敗が無いときの読込中の表示が無い"
        return violations
    }

    @Test
    fun `shared-leave-03 認証の確認に失敗したときだけ失敗の文言と再試行のボタンを出す`() {
        val file = File(ArchitectureScanner.resolveMainSourceRoot(), "MainActivity.kt")

        assertEquals(emptyList<String>(), unknownBranchViolations(file.readText()))
    }

    private val failed = """
        Text(text = stringResource(R.string.auth_check_failed_message))
        Button(
            onClick = { authViewModel.retryRefreshAuth() },
        ) {
            Text(stringResource(R.string.auth_check_retry_button_label))
        }
    """

    private val loading = """
        CircularProgressIndicator()
        Text(text = stringResource(R.string.loading_auth))
    """

    private fun screen(
        condition: String = "if (lastFailure.value != null)",
        thenBlock: String = failed,
        elseBlock: String = loading,
        branch: String = "is AuthState.Unknown ->",
    ): String = """
        when (val state = authState.value) {
            $branch {
                Box(modifier = Modifier.fillMaxSize()) {
                    $condition {
                        $thenBlock
                    } else {
                        $elseBlock
                    }
                }
            }

            is AuthState.Unauthenticated -> {
                LoginScreen(viewModel = authViewModel)
            }
        }
    """

    @Test
    fun `shared-leave-03 再試行の導線の検査は正しい形を通し条件の反転と入替と欠落を落とす`() {
        assertEquals(emptyList<String>(), unknownBranchViolations(screen()))

        val counterExamples = mapOf(
            "条件の反転" to screen(condition = "if (lastFailure.value == null)"),
            "then と else の入替" to screen(thenBlock = loading, elseBlock = failed),
            "ボタンの向き先の差し替え" to screen(thenBlock = failed.replace("retryRefreshAuth()", "refreshAuth()")),
            "失敗の文言が無い" to screen(thenBlock = failed.replace("auth_check_failed_message", "loading_auth")),
            "読込中の側にも再試行がある" to screen(elseBlock = loading + failed),
            "読込中の表示が無い" to screen(elseBlock = ""),
            "Unknown の分岐が無い" to screen(branch = "else ->"),
            "条件がコメントの中だけ" to screen(condition = "// if (lastFailure.value != null)\nif (true)"),
        )
        for ((name, source) in counterExamples) {
            assertFalse(name, unknownBranchViolations(source).isEmpty())
        }
    }
}
