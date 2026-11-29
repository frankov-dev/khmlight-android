package com.frankov_dev.khmlight.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.os.bundleOf
import androidx.core.text.HtmlCompat
import com.frankov_dev.khmlight.R
import com.frankov_dev.khmlight.data.AppReleaseInfo
import com.frankov_dev.khmlight.data.AppUpdateChecker
import com.frankov_dev.khmlight.data.PrefsManager
import com.frankov_dev.khmlight.databinding.BottomSheetUpdateAvailableBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class UpdateAvailableBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomSheetUpdateAvailableBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomSheetUpdateAvailableBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val args = arguments ?: run {
            view.post { if (isAdded) dismissAllowingStateLoss() }
            return
        }

        val currentVersion = args.getString(ARG_CURRENT_VERSION).orEmpty()
        val newVersion = args.getString(ARG_NEW_VERSION).orEmpty()
        val changelog = args.getString(ARG_CHANGELOG).orEmpty()
        val releaseUrl = args.getString(ARG_RELEASE_URL).orEmpty()
            .ifBlank { AppUpdateChecker.GITHUB_RELEASES_PAGE_URL }
        val apkUrl = args.getString(ARG_APK_URL)?.takeIf { it.isNotBlank() }
        val apkSize = args.getLong(ARG_APK_SIZE, -1L).takeIf { it > 0L }

        binding.tvUpdateVersions.text = getString(
            R.string.update_version_transition,
            currentVersion,
            newVersion
        )

        if (changelog.isNotBlank()) {
            binding.cardUpdateChangelog.visibility = View.VISIBLE
            binding.tvUpdateChangelog.text = formatReleaseMarkdown(changelog)
        } else {
            binding.cardUpdateChangelog.visibility = View.GONE
        }

        val primaryUrl = apkUrl ?: releaseUrl
        val sizeStr = AppUpdateChecker.formatFileSize(apkSize)
        binding.btnUpdateDownload.text = when {
            apkUrl != null && sizeStr.isNotEmpty() ->
                getString(R.string.update_download_apk_size, sizeStr)
            apkUrl != null ->
                getString(R.string.update_download_apk)
            else ->
                getString(R.string.update_open_github)
        }

        M3Motion.attachPressSpring(binding.btnUpdateDownload)
        binding.btnUpdateDownload.setOnClickListener {
            openUrl(primaryUrl)
            dismiss()
        }

        if (apkUrl != null) {
            binding.btnUpdateOpenRelease.visibility = View.VISIBLE
            binding.btnUpdateOpenRelease.setOnClickListener {
                openUrl(releaseUrl)
                dismiss()
            }
        } else {
            binding.btnUpdateOpenRelease.visibility = View.GONE
        }

        binding.btnUpdateSkip.setOnClickListener {
            if (newVersion.isNotBlank()) {
                PrefsManager(requireContext()).setSkippedUpdateVersion(newVersion)
            }
            dismiss()
        }

        binding.btnUpdateLater.setOnClickListener {
            dismiss()
        }
    }

    private fun openUrl(url: String) {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        if (!uri.scheme.equals("https", ignoreCase = true)) return
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    private fun formatReleaseMarkdown(raw: String): CharSequence {
        val html = markdownToHtml(raw)
        return HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT).trim()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private val HEADING_REGEX = Regex("""^(#{1,6})\s+(.+)$""")
        private val HR_REGEX = Regex("""^([-*_])\1{2,}$""")
        private val LINK_REGEX = Regex("""\[([^\]]+)]\((https?://[^)\s]+)\)""")
        private val BOLD_REGEX = Regex("""\*\*(.+?)\*\*|__(.+?)__""")
        private val ITALIC_REGEX = Regex("""(?<!\*)\*([^*\n]+)\*(?!\*)""")
        private val STRIKE_REGEX = Regex("""~~(.+?)~~""")
        private val CODE_REGEX = Regex("""`([^`]+)`""")
        private const val ARG_CURRENT_VERSION = "current_version"
        private const val ARG_NEW_VERSION = "new_version"
        private const val ARG_CHANGELOG = "changelog"
        private const val ARG_RELEASE_URL = "release_url"
        private const val ARG_APK_URL = "apk_url"
        private const val ARG_APK_SIZE = "apk_size"

        internal fun markdownToHtml(raw: String): String {
            val lines = raw.lines()
                .dropWhile { it.isBlank() }
                .dropWhile { it.trim().startsWith("# ") }
                .dropWhile { it.isBlank() }

            val htmlLines = mutableListOf<String>()
            var inCodeBlock = false

            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("```")) {
                    inCodeBlock = !inCodeBlock
                    continue
                }
                if (trimmed.isEmpty()) {
                    if (htmlLines.isNotEmpty() && htmlLines.last() != "<br>") {
                        htmlLines.add("<br>")
                    }
                    continue
                }
                if (!inCodeBlock && HR_REGEX.matches(trimmed)) {
                    if (htmlLines.isNotEmpty() && htmlLines.last() != "<br>") {
                        htmlLines.add("<br>")
                    }
                    continue
                }

                var escaped = trimmed
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")

                if (inCodeBlock) {
                    htmlLines.add("<tt>$escaped</tt>")
                    continue
                }

                val headingMatch = HEADING_REGEX.matchEntire(escaped)
                escaped = when {
                    headingMatch != null -> "<b>${headingMatch.groupValues[2].trim()}</b>"
                    escaped.startsWith("&gt; ") -> "<i>${escaped.removePrefix("&gt; ").trim()}</i>"
                    escaped.startsWith("- ") -> "• ${escaped.removePrefix("- ").trim()}"
                    escaped.startsWith("* ") -> "• ${escaped.removePrefix("* ").trim()}"
                    else -> escaped
                }

                escaped = LINK_REGEX.replace(escaped) { it.groupValues[1] }
                escaped = CODE_REGEX.replace(escaped) { "<tt>${it.groupValues[1]}</tt>" }
                escaped = BOLD_REGEX.replace(escaped) { match ->
                    val content = match.groupValues[1].ifEmpty { match.groupValues[2] }
                    "<b>$content</b>"
                }
                escaped = ITALIC_REGEX.replace(escaped) { "<i>${it.groupValues[1]}</i>" }
                escaped = STRIKE_REGEX.replace(escaped) { "<s>${it.groupValues[1]}</s>" }
                htmlLines.add(escaped)
            }

            return htmlLines.joinToString("<br>")
                .replace("(<br>){3,}".toRegex(), "<br><br>")
                .trim()
        }

        fun newInstance(
            currentVersion: String,
            release: AppReleaseInfo
        ): UpdateAvailableBottomSheet {
            return UpdateAvailableBottomSheet().apply {
                arguments = bundleOf(
                    ARG_CURRENT_VERSION to currentVersion,
                    ARG_NEW_VERSION to release.versionName,
                    ARG_CHANGELOG to release.changelog,
                    ARG_RELEASE_URL to release.releaseUrl,
                    ARG_APK_URL to release.apkDownloadUrl,
                    ARG_APK_SIZE to (release.apkSizeBytes ?: -1L)
                )
            }
        }
    }
}
