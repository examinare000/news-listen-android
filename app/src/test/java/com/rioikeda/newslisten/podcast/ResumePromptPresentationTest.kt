package com.rioikeda.newslisten.podcast

import com.rioikeda.newslisten.podcast.domain.ResumeChoice
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 再開の確認の表示（shared-sync-14）の検証。Compose を描画できないので、文言は資源ファイルの値、
 * 渡す順・ボタンと選択の対応・閉じる経路は画面のソースの構造、時間の書式は関数の戻り値で観測する。
 * ボタンがダイアログのどの枠にあるかは固定しない（画面上の並びは実機の確認項目）。
 */
class ResumePromptPresentationTest {

    private fun mainFile(path: String): File =
        listOf(File("app/src/main/$path"), File("src/main/$path")).firstOrNull { it.isFile }
            ?: error("$path が見つからない（cwd=${File(".").canonicalPath}）")

    private fun screenSource(): String =
        mainFile("java/com/rioikeda/newslisten/podcast/ui/AudioPlayerSection.kt").readText()

    /** 本文の書式へ、別の端末の位置 → この端末の位置の順で渡していなければ違反を返す。 */
    private fun messageArgumentViolations(code: String): List<String> {
        val expected = Regex(
            """stringResource\(\s*R\.string\.resume_prompt_message\s*,""" +
                """\s*formatTime\(\s*prompt\.otherDeviceSeconds\s*\)\s*,""" +
                """\s*formatTime\(\s*prompt\.thisDeviceSeconds\s*\)\s*,?\s*\)""",
        )
        return if (expected.containsMatchIn(code)) emptyList() else listOf("本文へ別の端末・この端末の順に渡していない")
    }

    /** [open] の位置の括弧に対応する閉じ括弧の位置。対応が取れなければ -1。 */
    private fun closingIndexOf(text: String, open: Int): Int {
        var depth = 0
        for (i in open until text.length) {
            when (text[i]) {
                '(', '{' -> depth++
                ')', '}' -> if (--depth == 0) return i
            }
        }
        return -1
    }

    /** `resumePrompt?.let` の中の `AlertDialog(` から、対応する閉じ括弧まで。切り出せなければ null。 */
    private fun resumeDialogOf(code: String): String? {
        val let = code.indexOf("resumePrompt?.let")
        if (let < 0) return null
        val start = code.indexOf("AlertDialog(", let)
        if (start < 0) return null
        val end = closingIndexOf(code, code.indexOf('(', start))
        return if (end < 0) null else code.substring(start, end + 1)
    }

    /**
     * ダイアログのボタンと選択の対応（文言の資源と選択の組）と、閉じる経路が選択をしないことの違反を返す。
     */
    private fun choiceWiringViolations(code: String): List<String> {
        val dialog = resumeDialogOf(code) ?: return listOf("再開の確認の AlertDialog を切り出せない")
        val violations = mutableListOf<String>()

        val pairs = Regex("""\bButton\(""").findAll(dialog).map { match ->
            // `Button(onClick = …) { 中身 }` の引数と中身。
            val argumentsEnd = closingIndexOf(dialog, match.range.last)
            val contentStart = if (argumentsEnd < 0) -1 else dialog.indexOf('{', argumentsEnd)
            val contentEnd = if (contentStart < 0) -1 else closingIndexOf(dialog, contentStart)
            if (contentEnd < 0) return@map "切り出せない" to "切り出せない"
            val label = Regex("""R\.string\.(\w+)""").find(dialog.substring(contentStart, contentEnd))?.groupValues?.get(1)
            val choice = Regex("""choosePosition\(\s*ResumeChoice\.(\w+)""")
                .find(dialog.substring(match.range.first, argumentsEnd))?.groupValues?.get(1)
            "$label" to "$choice"
        }.toList()
        val expected = listOf(
            "resume_prompt_other_device" to ResumeChoice.OtherDevice.name,
            "resume_prompt_this_device" to ResumeChoice.ThisDevice.name,
        )
        if (pairs.sortedBy { it.first } != expected) violations += "ボタンの文言と選択の組が違う: $pairs"

        val dismiss = Regex("""onDismissRequest\s*=\s*\{""").find(dialog)
        val dismissEnd = if (dismiss == null) -1 else closingIndexOf(dialog, dismiss.range.last)
        if (dismiss == null || dismissEnd < 0) {
            violations += "onDismissRequest を切り出せない"
        } else {
            val body = dialog.substring(dismiss.range.last, dismissEnd)
            if (!body.contains("dismissResumePrompt()")) violations += "閉じる経路が dismissResumePrompt を呼ばない"
            if (body.contains("choosePosition")) violations += "閉じる経路が選択をする"
        }
        return violations
    }

    @Test
    fun `shared-sync-14 確認の見出しと本文の書式と2つのボタンの文言が仕様どおりでボタンに位置の差し込みが無い`() {
        val xml = mainFile("res/values/strings.xml").readText()
        val values = Regex("""<string name="(resume_prompt_\w+)">(.*?)</string>""")
            .findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }

        // 値の完全一致なので、ボタンの文言に位置の差し込み（%）が足されても落ちる。
        assertEquals(
            mapOf(
                "resume_prompt_title" to "どちらの位置から続けますか",
                "resume_prompt_message" to "別の端末: %1\$s ／ この端末: %2\$s",
                "resume_prompt_other_device" to "別の端末の位置から",
                "resume_prompt_this_device" to "この端末の位置から",
            ),
            values,
        )
    }

    @Test
    fun `shared-sync-14 本文へ別の端末の位置とこの端末の位置をこの順に渡す`() {
        assertEquals(emptyList<String>(), messageArgumentViolations(screenSource()))
    }

    @Test
    fun `shared-sync-14 渡す順の検査は正しい形を通し2つの位置を入れ替えた文字列を落とす`() {
        val correct = """
            stringResource(
                R.string.resume_prompt_message,
                formatTime(prompt.otherDeviceSeconds),
                formatTime(prompt.thisDeviceSeconds),
            )
        """.trimIndent()
        assertEquals(emptyList<String>(), messageArgumentViolations(correct))

        val swapped = correct
            .replace("otherDeviceSeconds", "placeholder")
            .replace("thisDeviceSeconds", "otherDeviceSeconds")
            .replace("placeholder", "thisDeviceSeconds")
        assertFalse(messageArgumentViolations(swapped).isEmpty())
    }

    @Test
    fun `shared-sync-14 時間の書式は65秒と760秒を分と2桁の秒で表す`() {
        // 画面の private 関数のまま観測する（テストのために可視性を広げない）。
        val formatTime = Class.forName("com.rioikeda.newslisten.podcast.ui.AudioPlayerSectionKt")
            .getDeclaredMethod("formatTime", Double::class.javaPrimitiveType)
            .apply { isAccessible = true }

        assertEquals("1:05", formatTime.invoke(null, 65.0))
        assertEquals("12:40", formatTime.invoke(null, 760.0))
    }

    @Test
    fun `shared-sync-14 各ボタンは対応する選択を選び外側のタップと戻るは閉じるだけ`() {
        assertEquals(emptyList<String>(), choiceWiringViolations(screenSource()))
    }

    @Test
    fun `shared-sync-14 ボタンと選択の検査は正しい形を通し選択の入れ替えと閉じる経路での選択を落とす`() {
        val correct = """
            resumePrompt?.let { prompt ->
                AlertDialog(
                    onDismissRequest = { viewModel.dismissResumePrompt() },
                    confirmButton = {
                        Button(onClick = { scope.launch { viewModel.choosePosition(ResumeChoice.OtherDevice) } }) {
                            Text(stringResource(R.string.resume_prompt_other_device))
                        }
                    },
                    dismissButton = {
                        Button(onClick = { scope.launch { viewModel.choosePosition(ResumeChoice.ThisDevice) } }) {
                            Text(stringResource(R.string.resume_prompt_this_device))
                        }
                    },
                )
            }
        """.trimIndent()
        assertEquals(emptyList<String>(), choiceWiringViolations(correct))

        val slotsSwapped = correct
            .replace("confirmButton", "placeholder")
            .replace("dismissButton", "confirmButton")
            .replace("placeholder", "dismissButton")
        assertEquals("枠の入れ替えは違反にしない", emptyList<String>(), choiceWiringViolations(slotsSwapped))

        val choicesSwapped = correct
            .replace("ResumeChoice.OtherDevice", "placeholder")
            .replace("ResumeChoice.ThisDevice", "ResumeChoice.OtherDevice")
            .replace("placeholder", "ResumeChoice.ThisDevice")
        assertFalse("選択の入れ替え", choiceWiringViolations(choicesSwapped).isEmpty())

        val labelsSwapped = correct
            .replace("R.string.resume_prompt_other_device", "placeholder")
            .replace("R.string.resume_prompt_this_device", "R.string.resume_prompt_other_device")
            .replace("placeholder", "R.string.resume_prompt_this_device")
        assertFalse("文言の入れ替え", choiceWiringViolations(labelsSwapped).isEmpty())

        val dismissChooses = correct.replace(
            "onDismissRequest = { viewModel.dismissResumePrompt() }",
            "onDismissRequest = { viewModel.choosePosition(ResumeChoice.OtherDevice) }",
        )
        assertFalse("閉じる経路で選択", choiceWiringViolations(dismissChooses).isEmpty())
    }
}
