package com.sixgod.tvlite

import android.graphics.Color
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class GroupAdapter(
    private val onSelectGroup: (String) -> Unit,
    private val onMoveRight: () -> Unit
) : RecyclerView.Adapter<GroupAdapter.VH>() {

    private var items: List<String> = emptyList()
    private var activeGroup: String = "全部"

    fun submit(groups: List<String>, selected: String) {
        items = groups
        activeGroup = selected
        notifyDataSetChanged()
    }

    fun setActive(group: String) {
        activeGroup = group
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_group, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val group = items[position]
        val isActive = group == activeGroup
        holder.label.text = group
        holder.itemView.isSelected = isActive
        holder.label.setTextColor(if (isActive) Color.parseColor("#60A5FA") else Color.WHITE)

        holder.itemView.setOnClickListener {
            activeGroup = group
            notifyDataSetChanged()
            onSelectGroup(group)
        }
        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && activeGroup != group) {
                activeGroup = group
                onSelectGroup(group)
            }
        }
        holder.itemView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                onMoveRight()
                true
            } else {
                false
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val label: TextView = view.findViewById(R.id.tvGroupName)
    }
}

class ChannelAdapter(
    private val onPlay: (TvChannel) -> Unit,
    private val onMoveLeft: () -> Unit
) : RecyclerView.Adapter<ChannelAdapter.VH>() {

    private var items: List<TvChannel> = emptyList()
    private var playingId: String = ""

    fun submit(channels: List<TvChannel>, currentId: String) {
        items = channels
        playingId = currentId
        notifyDataSetChanged()
    }

    fun setPlayingId(id: String) {
        playingId = id
        notifyDataSetChanged()
    }

    fun indexOfChannel(id: String): Int = items.indexOfFirst { it.id == id }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_channel, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ch = items[position]
        val isPlaying = ch.id == playingId
        holder.number.text = String.format("%02d", ch.number)
        holder.name.text = ch.name
        holder.meta.text = if (ch.latencyMs > 0) "${ch.latencyMs}ms" else "${ch.lineCount}线"
        holder.itemView.isSelected = isPlaying
        holder.name.setTextColor(if (isPlaying) Color.parseColor("#38BDF8") else Color.WHITE)

        holder.itemView.setOnClickListener { onPlay(ch) }
        holder.itemView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                onMoveLeft()
                true
            } else {
                false
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val number: TextView = view.findViewById(R.id.tvChannelNumber)
        val name: TextView = view.findViewById(R.id.tvChannelName)
        val meta: TextView = view.findViewById(R.id.tvChannelMeta)
    }
}
