package com.example.callrecorder

import android.annotation.SuppressLint
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.callrecorder.databinding.ItemRecordingBinding
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

data class RecordingItem(val file: File, val durationMs: Long)

class RecordingsAdapter(
    private val onPlay: (RecordingItem) -> Unit,
    private val onShare: (RecordingItem) -> Unit,
    private val onDelete: (RecordingItem) -> Unit
) : RecyclerView.Adapter<RecordingsAdapter.ViewHolder>() {

    private var items: List<RecordingItem> = emptyList()
    private var playingPath: String? = null

    class ViewHolder(val binding: ItemRecordingBinding) : RecyclerView.ViewHolder(binding.root)

    @SuppressLint("NotifyDataSetChanged")
    fun submit(newItems: List<RecordingItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setPlaying(path: String?) {
        playingPath = path
        notifyDataSetChanged()
    }

    fun isPlaying(path: String): Boolean = playingPath == path

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ItemRecordingBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val context = holder.itemView.context
        val name = item.file.name

        val typeRes = when {
            name.startsWith("Call_") -> R.string.type_call
            name.startsWith("BT_") -> R.string.type_bluetooth
            else -> R.string.type_other
        }
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(item.file.lastModified()))
        holder.binding.itemTitle.text = "${context.getString(typeRes)} • $date"
        holder.binding.itemSubtitle.text =
            "${formatDuration(item.durationMs)} • ${Formatter.formatShortFileSize(context, item.file.length())}"

        val isPlaying = item.file.absolutePath == playingPath
        holder.binding.btnPlay.setImageResource(if (isPlaying) R.drawable.ic_stop else R.drawable.ic_play)
        holder.binding.btnPlay.contentDescription =
            context.getString(if (isPlaying) R.string.cd_stop else R.string.cd_play)

        holder.binding.btnPlay.setOnClickListener { onPlay(item) }
        holder.binding.btnShare.setOnClickListener { onShare(item) }
        holder.binding.btnDelete.setOnClickListener { onDelete(item) }
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000
        return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
    }
}
