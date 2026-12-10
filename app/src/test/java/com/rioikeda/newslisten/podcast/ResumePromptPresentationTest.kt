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

    /** 現物と同じ形のダイアログ。条件を崩した対照はこれを書き換えて作る。 */
    private val resumeDialogSample = """
        resumePrompt?.let { prompt ->
            AlertDialog(
                onDismissRequest = { viewModel.dismissResumePrompt() },
                title = { Text(stringResource(R.string.resume_prompt_title)) },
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

    private fun withSlotsSwapped(code: String): String = code
        .replace("confirmButton", "placeholder")
        .replace("dismissButton", "confirmButton")
        .replace("placeholder", "dismissButton")

    /** ダイアログの `title = { … }` の本体が、見出しの資源を出す `Text` の 1 つだけでなければ違反を返す。 */
    private fun resumeTitleViolations(code: String): List<String> {
        val dialog = resumeDialogOf(code) ?: return listOf("再開の確認の AlertDialog を切り出せない")
        val title = Regex("""\btitle\s*=\s*\{""").find(dialog) ?: return listOf("title の引数が無い")
        val end = closingIndexOf(dialog, title.range.last)
        if (end < 0) return listOf("title の本体を切り出せない")
        val body = dialog.substring(title.range.last + 1, end).trim()
        val resourceTextOnly = Regex("""Text\(\s*stringResource\(\s*R\.string\.resume_prompt_title\s*\)\s*\)""")
        return if (resourceTextOnly.matches(body)) emptyList() else listOf("title が見出しの資源を出さない: $body")
    }

    @Test
    fun `shared-sync-14 C4 確認の見出しは見出しの資源を出す`() {
        assertEquals(emptyList<String>(), resumeTitleViolations(screenSource()))
    }

    @Test
    fun `shared-sync-14 C4 見出しの検査は正しい形を通し別の資源と欠落と直書きを落とす`() {
        assertEquals(emptyList<String>(), resumeTitleViolations(resumeDialogSample))
        assertEquals(
            "枠の入れ替えは違反にしない",
            emptyList<String>(),
            resumeTitleViolations(withSlotsSwapped(resumeDialogSample)),
        )

        val title = "title = { Text(stringResource(R.string.resume_prompt_title)) },"
        val otherResource = resumeDialogSample.replace("R.string.resume_prompt_title", "R.string.resume_prompt_message")
        assertEquals("別の資源", listOf(TITLE_NOT_RESOURCE), violationKinds(resumeTitleViolations(otherResource)))
        assertEquals(
            "title の引数が無い",
            listOf("title の引数が無い"),
            resumeTitleViolations(resumeDialogSample.replace(title, "")),
        )
        val literal = resumeDialogSample.replace(title, "title = { Text(\"どちらの位置から続けますか\") },")
        assertEquals("文字列の直書き", listOf(TITLE_NOT_RESOURCE), violationKinds(resumeTitleViolations(literal)))
        val noDialog = resumeDialogSample.replace("resumePrompt?.let", "other?.let")
        assertEquals("ダイアログを切り出せない", listOf(NO_DIALOG), resumeTitleViolations(noDialog))
    }

    @Test
    fun `shared-sync-14 C4 見出しの検査は他の資源を連結した見出しを落とす`() {
        val concatenated = resumeDialogSample.replace(
            "Text(stringResource(R.string.resume_prompt_title))",
            "Text(stringResource(R.string.resume_prompt_title) + stringResource(R.string.resume_prompt_message))",
        )

        assertEquals(listOf(TITLE_NOT_RESOURCE), violationKinds(resumeTitleViolations(concatenated)))
    }

    @Test
    fun `shared-sync-14 C4 見出しの検査は見出しの後に2つ目の要素を置いた形を落とす`() {
        val title = "Text(stringResource(R.string.resume_prompt_title))"
        val secondElement = resumeDialogSample.replace(title, "$title\nText(formatTime(prompt.otherDeviceSeconds))")

        assertEquals(listOf(TITLE_NOT_RESOURCE), violationKinds(resumeTitleViolations(secondElement)))
    }

    private val expectedResumePromptStrings = mapOf(
        "resume_prompt_title" to "どちらの位置から続けますか",
        "resume_prompt_message" to "別の端末: %1\$s ／ この端末: %2\$s",
        "resume_prompt_other_device" to "別の端末の位置から",
        "resume_prompt_this_device" to "この端末の位置から",
    )

    private fun resumePromptStringsOf(xml: String): Map<String, String> =
        Regex("""<string name="(resume_prompt_\w+)">(.*?)</string>""")
            .findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }

    /** 確認の文言の資源の欠け・余り・値の違いを 1 件ずつ違反として返す。 */
    private fun resumePromptStringViolations(xml: String): List<String> {
        val actual = resumePromptStringsOf(xml)
        return (expectedResumePromptStrings.keys + actual.keys)
            .filter { expectedResumePromptStrings[it] != actual[it] }
            .map { "$it が仕様と違う（期待: ${expectedResumePromptStrings[it]}、実際: ${actual[it]}）" }
    }

    @Test
    fun `shared-sync-14 C5 C9 確認の文言の資源は仕様の4件と一致する`() {
        val xml = mainFile("res/values/strings.xml").readText()

        assertFalse("確認の文言の資源が 1 件も読めない", resumePromptStringsOf(xml).isEmpty())
        assertEquals(emptyList<String>(), resumePromptStringViolations(xml))
    }

    @Test
    fun `shared-sync-14 C5 C9 文言の検査は正しい形を通し値の違いと欠けと余りを落とす`() {
        val correct = """
            <resources>
                <string name="app_name">NewsListen</string>
                <string name="resume_prompt_title">どちらの位置から続けますか</string>
                <string name="resume_prompt_message">別の端末: %1${'$'}s ／ この端末: %2${'$'}s</string>
                <string name="resume_prompt_other_device">別の端末の位置から</string>
                <string name="resume_prompt_this_device">この端末の位置から</string>
            </resources>
        """.trimIndent()
        assertEquals(emptyList<String>(), resumePromptStringViolations(correct))

        for ((key, value) in expectedResumePromptStrings) {
            val changed = correct.replace(">$value<", ">${value}の変更<")
            assertFalse("$key の値が違う", resumePromptStringViolations(changed).isEmpty())
        }
        val positionInButton = correct.replace(">別の端末の位置から<", ">別の端末の位置から %1\$s<")
        assertFalse("ボタンの文言に差し込み", resumePromptStringViolations(positionInButton).isEmpty())
        val missing = correct.replace("<string name=\"resume_prompt_this_device\">この端末の位置から</string>", "")
        assertFalse("1 件の欠け", resumePromptStringViolations(missing).isEmpty())
        val extra = correct.replace("</resources>", "<string name=\"resume_prompt_extra\">x</string>\n</resources>")
        assertFalse("5 件目", resumePromptStringViolations(extra).isEmpty())
    }

    /**
     * ダイアログの押せる要素が 2 つでなければ違反を返す。
     * 部品の種類を増やしても落ちるように、部品の名前でなく `onClick =` と `clickable` を数える。
     */
    private fun resumePressableViolations(code: String): List<String> {
        val dialog = resumeDialogOf(code) ?: return listOf("再開の確認の AlertDialog を切り出せない")
        val violations = mutableListOf<String>()
        val clicks = Regex("""\bonClick\s*=""").findAll(dialog).count()
        if (clicks != 2) violations += "onClick = が 2 つでない（実際: $clicks）"
        val clickables = Regex("""\bclickable\b""").findAll(dialog).count()
        if (clickables != 0) violations += "clickable がある（実際: $clickables）"
        return violations
    }

    @Test
    fun `shared-sync-14 C7 確認の押せる要素は2つ`() {
        assertEquals(emptyList<String>(), resumePressableViolations(screenSource()))
    }

    @Test
    fun `shared-sync-14 C7 押せる要素の検査は正しい形を通し3つ目と1つだけを落とす`() {
        assertEquals(emptyList<String>(), resumePressableViolations(resumeDialogSample))
        assertEquals(
            "枠の入れ替えは違反にしない",
            emptyList<String>(),
            resumePressableViolations(withSlotsSwapped(resumeDialogSample)),
        )

        val textButton = resumeDialogSample.replace(
            "confirmButton = {",
            "confirmButton = {\nTextButton(onClick = { viewModel.dismissResumePrompt() }) { Text(\"x\") }",
        )
        assertEquals(
            "別の種類のボタンを足す",
            listOf("onClick = が 2 つでない（実際: 3）"),
            resumePressableViolations(textButton),
        )
        val clickable = resumeDialogSample.replace(
            "confirmButton = {",
            "confirmButton = {\nText(\"x\", modifier = Modifier.clickable { })",
        )
        assertEquals("clickable を足す", listOf("clickable がある（実際: 1）"), resumePressableViolations(clickable))
        val oneButton = resumeDialogSample.substringBefore("dismissButton = {") + "dismissButton = {},\n    )\n}"
        assertEquals(
            "ボタンが 1 つ",
            listOf("onClick = が 2 つでない（実際: 1）"),
            resumePressableViolations(oneButton),
        )
        val noDialog = resumeDialogSample.replace("resumePrompt?.let", "other?.let")
        assertEquals("ダイアログを切り出せない", listOf(NO_DIALOG), resumePressableViolations(noDialog))
    }

    /**
     * `Button(` が 2 つでないか、各ボタンの中身が文言の資源を出す `Text` の 1 つだけでなければ違反を返す。
     * 数も見るのは、片方を別の部品に替えるとその中身が検査の対象から外れるため。
     */
    private fun resumeButtonContentViolations(code: String): List<String> {
        val dialog = resumeDialogOf(code) ?: return listOf("再開の確認の AlertDialog を切り出せない")
        val buttons = Regex("""\bButton\(""").findAll(dialog).toList()
        if (buttons.isEmpty()) return listOf("ダイアログに Button( が無い")
        val countViolations =
            if (buttons.size == 2) emptyList() else listOf("Button( が 2 つでない（実際: ${buttons.size}）")
        val resourceTextOnly = Regex("""Text\(\s*stringResource\(\s*R\.string\.resume_prompt_\w+\s*\)\s*\)""")
        return countViolations + buttons.mapNotNull { match ->
            val argumentsEnd = closingIndexOf(dialog, match.range.last)
            val contentStart = if (argumentsEnd < 0) -1 else dialog.indexOf('{', argumentsEnd)
            val contentEnd = if (contentStart < 0) -1 else closingIndexOf(dialog, contentStart)
            if (contentEnd < 0) return@mapNotNull "ボタンの中身を切り出せない"
            val content = dialog.substring(contentStart + 1, contentEnd).trim()
            if (resourceTextOnly.matches(content)) null else "ボタンの中身が文言の資源の Text 1 つでない: $content"
        }
    }

    @Test
    fun `shared-sync-14 C12 確認のボタンの中身は文言の資源だけ`() {
        assertEquals(emptyList<String>(), resumeButtonContentViolations(screenSource()))
    }

    @Test
    fun `shared-sync-14 C12 ボタンの中身の検査は正しい形を通し位置を付けた形を落とす`() {
        assertEquals(emptyList<String>(), resumeButtonContentViolations(resumeDialogSample))

        val otherLabel = "Text(stringResource(R.string.resume_prompt_other_device))"
        val thisLabel = "Text(stringResource(R.string.resume_prompt_this_device))"
        val concatenated = resumeDialogSample.replace(
            otherLabel,
            "Text(stringResource(R.string.resume_prompt_other_device) + \" \" + formatTime(prompt.otherDeviceSeconds))",
        )
        assertEquals(
            "位置の連結",
            listOf(BUTTON_CONTENT_NOT_RESOURCE),
            violationKinds(resumeButtonContentViolations(concatenated)),
        )
        val formatArgument = resumeDialogSample.replace(
            otherLabel,
            "Text(stringResource(R.string.resume_prompt_other_device, formatTime(prompt.otherDeviceSeconds)))",
        )
        assertEquals(
            "資源の 2 つ目の引数",
            listOf(BUTTON_CONTENT_NOT_RESOURCE),
            violationKinds(resumeButtonContentViolations(formatArgument)),
        )
        val secondText = resumeDialogSample.replace(thisLabel, "$thisLabel\nText(formatTime(prompt.thisDeviceSeconds))")
        assertEquals(
            "2 つ目の Text",
            listOf(BUTTON_CONTENT_NOT_RESOURCE),
            violationKinds(resumeButtonContentViolations(secondText)),
        )
        val template = resumeDialogSample.replace(
            thisLabel,
            "Text(\"\${stringResource(R.string.resume_prompt_this_device)}\")",
        )
        assertEquals(
            "文字列テンプレート",
            listOf(BUTTON_CONTENT_NOT_RESOURCE),
            violationKinds(resumeButtonContentViolations(template)),
        )
        val noButton = resumeDialogSample.replace("Button(onClick", "Chip(onClick")
        assertEquals("Button( が無い", listOf("ダイアログに Button( が無い"), resumeButtonContentViolations(noButton))
    }

    @Test
    fun `shared-sync-14 C12 ボタンの中身の検査は片方を TextButton にして位置を連結した形を落とす`() {
        val textButtonWithPosition = resumeDialogSample
            .replace(
                "Button(onClick = { scope.launch { viewModel.choosePosition(ResumeChoice.OtherDevice)",
                "TextButton(onClick = { scope.launch { viewModel.choosePosition(ResumeChoice.OtherDevice)",
            )
            .replace(
                "Text(stringResource(R.string.resume_prompt_other_device))",
                "Text(stringResource(R.string.resume_prompt_other_device) + formatTime(prompt.otherDeviceSeconds))",
            )

        assertEquals(
            listOf("Button( が 2 つでない（実際: 1）"),
            resumeButtonContentViolations(textButtonWithPosition),
        )
    }

    @Test
    fun `shared-sync-14 C12 ボタンの中身の検査は Button が3つの形を落とす`() {
        val threeButtons = resumeDialogSample.replace(
            "confirmButton = {",
            "confirmButton = {\nButton(onClick = { }) { Text(stringResource(R.string.resume_prompt_this_device)) }",
        )

        assertEquals(listOf("Button( が 2 つでない（実際: 3）"), resumeButtonContentViolations(threeButtons))
    }

    /** 違反の文から、対象の本文を写した可変部分を除いた種類を返す。 */
    private fun violationKinds(violations: List<String>): List<String> = violations.map { it.substringBefore(":") }

    private companion object {
        const val NO_DIALOG = "再開の確認の AlertDialog を切り出せない"
        const val TITLE_NOT_RESOURCE = "title が見出しの資源を出さない"
        const val BUTTON_CONTENT_NOT_RESOURCE = "ボタンの中身が文言の資源の Text 1 つでない"
    }
}
