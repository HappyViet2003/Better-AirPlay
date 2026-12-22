package io.github.happyviet2003.betterairplay.update

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import androidx.core.text.inSpans
import io.github.happyviet2003.betterairplay.R
import io.github.happyviet2003.betterairplay.core.update.NoteLine
import io.github.happyviet2003.betterairplay.core.update.ReleaseNotes
import io.github.happyviet2003.betterairplay.core.update.UpdateProblem
import io.github.happyviet2003.betterairplay.core.update.UpdateSnapshot
import io.github.happyviet2003.betterairplay.core.update.UpdateState

internal fun statusOf(context: Context, snapshot: UpdateSnapshot): UpdateStatus {
    val version = snapshot.release?.version?.toString()
    val message = when (snapshot.state) {
        UpdateState.NOT_CHECKED -> ""
        UpdateState.CHECKING -> context.getString(R.string.update_status_checking)
        UpdateState.UP_TO_DATE -> context.getString(R.string.update_status_current, UpdateConfig.installedVersion)
        UpdateState.AVAILABLE ->
            context.getString(if (snapshot.offered) R.string.update_status_available else R.string.update_status_skipped, version)
        UpdateState.DOWNLOADING -> context.getString(R.string.update_status_downloading, snapshot.progress)
        UpdateState.INSTALLING -> context.getString(R.string.update_status_installing)
        UpdateState.FAILED, UpdateState.INSTALL_FAILED -> problemText(context, snapshot.problem, snapshot.detail)
    }
    return UpdateStatus(message, snapshot.offered, version)
}

internal fun problemText(context: Context, problem: UpdateProblem?, detail: String?): String = when (problem) {
    UpdateProblem.OFFLINE -> context.getString(R.string.update_problem_offline)
    UpdateProblem.TIMEOUT -> context.getString(R.string.update_problem_timeout)
    UpdateProblem.RATE_LIMITED -> context.getString(R.string.update_problem_rate_limited)
    UpdateProblem.SERVER -> context.getString(R.string.update_problem_server, detail ?: "?")
    UpdateProblem.BAD_RELEASE -> context.getString(R.string.update_problem_bad_release)
    UpdateProblem.INSECURE -> context.getString(R.string.update_problem_insecure)
    UpdateProblem.TOO_LARGE -> context.getString(R.string.update_problem_too_large)
    UpdateProblem.NO_SPACE -> context.getString(R.string.update_problem_no_space)
    UpdateProblem.CHECKSUM -> context.getString(R.string.update_problem_checksum)
    UpdateProblem.CANCELLED -> context.getString(R.string.update_problem_cancelled)
    UpdateProblem.BAD_APK -> context.getString(R.string.update_problem_bad_apk)
    UpdateProblem.WRONG_PACKAGE -> context.getString(R.string.update_problem_wrong_package)
    UpdateProblem.NOT_NEWER -> context.getString(R.string.update_problem_not_newer)
    UpdateProblem.WRONG_SIGNATURE -> context.getString(R.string.update_problem_wrong_signature)
    UpdateProblem.BLOCKED -> context.getString(R.string.update_problem_blocked)
    UpdateProblem.CONFLICT -> context.getString(R.string.update_problem_conflict)
    UpdateProblem.INCOMPATIBLE -> context.getString(R.string.update_problem_incompatible)
    UpdateProblem.INSTALL, null -> context.getString(R.string.update_problem_install)
}

internal fun notesText(context: Context, markdown: String): CharSequence {
    val lines = ReleaseNotes.parse(markdown)
    if (lines.isEmpty()) return context.getString(R.string.update_whats_new_empty)
    val indent = (16 * context.resources.displayMetrics.density).toInt()
    val text = SpannableStringBuilder()
    for (line in lines) {
        if (text.isNotEmpty()) text.append(if (line.kind == NoteLine.Kind.HEADING) "\n\n" else "\n")
        when (line.kind) {
            NoteLine.Kind.HEADING -> text.inSpans(StyleSpan(Typeface.BOLD), RelativeSizeSpan(1.15f)) { append(line.text) }
            NoteLine.Kind.BULLET -> {
                val start = text.length
                text.append("•  ").append(line.text)
                text.setSpan(LeadingMarginSpan.Standard(0, indent), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            NoteLine.Kind.TEXT -> text.append(line.text)
        }
    }
    return text
}
