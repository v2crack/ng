package com.v2ray.ang.ui

import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.loadingindicator.LoadingIndicator
import com.v2ray.ang.R
import com.v2ray.ang.dto.SubscriptionUpdateResult
import com.v2ray.ang.handler.SubscriptionUpdateCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows progress until an interactive refresh completes or the user cancels it. */
object SubscriptionUpdateDialog {
    fun show(
        activity: BaseActivity,
        update: (SubscriptionUpdateCancellation) -> SubscriptionUpdateResult,
        onCancelled: () -> Unit = {},
        onComplete: (SubscriptionUpdateResult) -> Unit,
    ) {
        val cancellation = SubscriptionUpdateCancellation()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(8))
            addView(LoadingIndicator(activity), LinearLayout.LayoutParams(-2, -2))
            addView(TextView(activity).apply {
                setText(R.string.subscription_update_in_progress)
                textSize = 16f
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(20) })
        }
        var job: Job? = null
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.title_sub_update)
            .setView(content)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                cancellation.cancel()
                job?.cancel()
                onCancelled()
            }
            .setOnCancelListener {
                cancellation.cancel()
                job?.cancel()
                onCancelled()
            }
            .create()
        val observer = object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                cancellation.cancel()
                job?.cancel()
                dialog.dismiss()
            }
        }
        activity.lifecycle.addObserver(observer)
        dialog.setOnDismissListener { activity.lifecycle.removeObserver(observer) }
        dialog.show()
        job = activity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { update(cancellation) }
                cancellation.check()
                dialog.dismiss()
                onComplete(result)
            } finally {
                if (dialog.isShowing) dialog.dismiss()
            }
        }
    }
}
