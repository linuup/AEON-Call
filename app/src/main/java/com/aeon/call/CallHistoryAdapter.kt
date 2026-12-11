package com.aeon.call

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.aeon.call.CallHistoryStore.CallRecord
import com.aeon.call.databinding.ItemCallHistoryBinding
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class CallHistoryAdapter(
    private val onRedial: (CallRecord) -> Unit,
    private val onLongDelete: (CallRecord) -> Unit
) : RecyclerView.Adapter<CallHistoryAdapter.ViewHolder>() {

    private var items: List<CallRecord> = emptyList()

    fun submitList(newItems: List<CallRecord>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemCallHistoryBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemCallHistoryBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(record: CallRecord) {
            binding.tvItemPhone.text = record.phone
            if (record.hasExtension) {
                val hash = if (record.appendHash) "#" else ""
                binding.tvItemExt.text = "转 ${record.ext}$hash"
                binding.tvItemMeta.text =
                    "${formatTime(record.timestamp)} · 分机 ${record.dialMode().label}"
            } else {
                binding.tvItemExt.text = "直拨"
                binding.tvItemMeta.text = "${formatTime(record.timestamp)} · 普通手机号"
            }

            binding.btnItemRedial.setOnClickListener { onRedial(record) }
            binding.root.setOnLongClickListener {
                onLongDelete(record)
                true
            }
        }
    }

    private fun formatTime(timestamp: Long): String {
        val now = System.currentTimeMillis()
        val diff = now - timestamp
        if (diff in 0..59_999L) return "刚刚"
        if (diff in 60_000L..3_599_999L) return "${diff / 60_000L}分钟前"

        val calNow = Calendar.getInstance()
        val calTarget = Calendar.getInstance().apply { timeInMillis = timestamp }
        val sameDay = calNow.get(Calendar.YEAR) == calTarget.get(Calendar.YEAR) &&
            calNow.get(Calendar.DAY_OF_YEAR) == calTarget.get(Calendar.DAY_OF_YEAR)

        val pattern = if (sameDay) "今天 HH:mm" else "MM-dd HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))
    }
}
