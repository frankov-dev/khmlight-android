package com.frankov_dev.khmlight

import com.frankov_dev.khmlight.data.AppUpdateChecker
import com.frankov_dev.khmlight.ui.UpdateAvailableBottomSheet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdateChecker.isNewerVersion("1.2", "1.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.2.0", "1.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.1.2", "1.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("1.10.0", "1.2.9"))
        assertTrue(AppUpdateChecker.isNewerVersion("2.0", "1.9.9"))

        assertFalse(AppUpdateChecker.isNewerVersion("1.1.1", "1.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.1.1", "1.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.1.0", "1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.1.0", "1.1.1"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.0", "1.1.1"))
    }

    @Test
    fun stripsPreReleaseSuffixesWhenComparing() {
        assertTrue(AppUpdateChecker.isNewerVersion("v1.2.0-beta1", "1.1.1"))
        assertTrue(AppUpdateChecker.isNewerVersion("release-v1.2.0", "1.1.1"))
        assertEquals("1.2.0", AppUpdateChecker.normalizeVersion("release-v1.2.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("1.1.1-hotfix", "1.1.1"))
    }

    @Test
    fun formatsApkFileSizeHumanReadably() {
        assertEquals("", AppUpdateChecker.formatFileSize(null))
        assertEquals("", AppUpdateChecker.formatFileSize(0L))
        assertEquals("512 КБ", AppUpdateChecker.formatFileSize(512L * 1024L))
        assertEquals("4.5 МБ", AppUpdateChecker.formatFileSize((4.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun convertsReleaseMarkdownToCleanHtmlWithoutRawSyntax() {
        val md = """
            # KHMlight v2.0.0

            ## Що нового

            - **Новий бекенд:** перехід на `/api/current` та **`Оновлено · +1 год`**.
            - *Курсив* і ~~старе~~ + [Документація](https://github.com/frankov-dev/khmlight-android).
            > Важлива примітка
            ---
            1. Завантажте **`KHMlight-v2.0.0.apk`**.
        """.trimIndent()

        val html = UpdateAvailableBottomSheet.markdownToHtml(md)
        assertFalse(html.contains("# "))
        assertFalse(html.contains("## "))
        assertFalse(html.contains("**"))
        assertFalse(html.contains("`"))
        assertFalse(html.contains("~~"))
        assertFalse(html.contains("---"))
        assertFalse(html.contains("https://"))
        assertTrue(html.contains("<b>Що нового</b>"))
        assertTrue(html.contains("• <b>Новий бекенд:</b> перехід на <tt>/api/current</tt> та <b><tt>Оновлено · +1 год</tt></b>."))
        assertTrue(html.contains("<i>Курсив</i>"))
        assertTrue(html.contains("<s>старе</s>"))
        assertTrue(html.contains("Документація"))
        assertTrue(html.contains("<i>Важлива примітка</i>"))
    }
}
