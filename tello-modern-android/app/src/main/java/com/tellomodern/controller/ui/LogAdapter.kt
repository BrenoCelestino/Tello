package com.tellomodern.controller.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.tellomodern.controller.R
import com.tellomodern.controller.logging.TelloLogManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LogAdapter : RecyclerView.Adapter<LogAdapter.VH>() {

    private var items: List<TelloLogManager.LogEntry> = emptyList()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun submitList(newItems: List<TelloLogManager.LogEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_log_entry, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val cmdTag = if (item.cmdIdHex != null) " [${item.cmdIdHex}]" else ""
        holder.txtTimeCat.text = "${timeFmt.format(Date(item.timestampMs))} [${item.level.name.first()}][${item.category.name}]$cmdTag"
        holder.txtTimeCat.setTextColor(colorFor(item))
        holder.txtTitle.text = item.title
        holder.txtDetail.text = item.detail
        if (!item.hexPayload.isNullOrEmpty()) {
            holder.txtHex.visibility = View.VISIBLE
            holder.txtHex.text = "HEX: ${item.hexPayload}"
        } else {
            holder.txtHex.visibility = View.GONE
        }
    }

    override fun getItemCount(): Int = items.size

    private fun colorFor(entry: TelloLogManager.LogEntry): Int = when {
        entry.level == TelloLogManager.Level.ERROR -> Color.parseColor("#EF4444")
        entry.level == TelloLogManager.Level.WARN -> Color.parseColor("#F59E0B")
        entry.category == TelloLogManager.Category.TX -> Color.parseColor("#00E5FF")
        entry.category == TelloLogManager.Category.RX -> Color.parseColor("#22C55E")
        entry.category == TelloLogManager.Category.TLM -> Color.parseColor("#60A5FA")
        entry.category == TelloLogManager.Category.VID -> Color.parseColor("#C084FC")
        else -> Color.parseColor("#94A3B8")
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val txtTimeCat: TextView = view.findViewById(R.id.txtLogTimeCat)
        val txtTitle: TextView = view.findViewById(R.id.txtLogTitle)
        val txtDetail: TextView = view.findViewById(R.id.txtLogDetail)
        val txtHex: TextView = view.findViewById(R.id.txtLogHex)
    }
}
