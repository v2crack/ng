package com.v2ray.ang.ui

import android.os.Bundle
import android.graphics.Paint
import android.widget.TextView
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.util.Utils

class PrimeFragment : Fragment() {
    private val headerLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        view?.let(::updateHeaderInset)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        activity?.findViewById<View>(R.id.main_header)?.addOnLayoutChangeListener(headerLayoutListener)
        updateHeaderInset(view)
    }

    override fun onDestroyView() {
        activity?.findViewById<View>(R.id.main_header)?.removeOnLayoutChangeListener(headerLayoutListener)
        super.onDestroyView()
    }

    private fun updateHeaderInset(root: View) {
        val splitBar = activity?.findViewById<View>(R.id.byedpi_split_bar)
        val extra = splitBar?.takeIf { it.isShown }?.height ?: 0
        val top = (128 * resources.displayMetrics.density).toInt() + extra
        if (root.paddingTop != top) root.setPadding(root.paddingLeft, top, root.paddingRight, root.paddingBottom)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.fragment_prime, container, false).apply {
            findViewById<TextView>(R.id.prime_old_price).apply { paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG }
            findViewById<View>(R.id.prime_telegram).setOnClickListener {
                Utils.openUri(requireContext(), AppConfig.TG_CHANNEL_URL)
            }
        }
}
