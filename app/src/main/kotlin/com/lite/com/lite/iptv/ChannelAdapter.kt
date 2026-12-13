package com.lite.iptv

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class ChannelAdapter(
    private val onFocused: (Int) -> Unit,
    private val onClicked: (Int) -> Unit
) : RecyclerView.Adapter<ChannelAdapter.Holder>() {

    private var items: List<Channel> = emptyList()
    private var playing = 0

    class Holder(val label: TextView) : RecyclerView.ViewHolder(label)

    fun submit(channels: List<Channel>, selected: Int) {
        items = channels
        playing = selected
        notifyDataSetChanged()
    }

    fun setPlaying(position: Int) {
        if (position == playing) return
        val previous = playing
        playing = position
        notifyItemChanged(previous)
        notifyItemChanged(position)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false)
        val holder = Holder(view as TextView)
        view.setOnFocusChangeListener { _, focused ->
            val position = holder.bindingAdapterPosition
            if (focused && position != RecyclerView.NO_POSITION) onFocused(position)
        }
        view.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onClicked(position)
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.label.text = "${position + 1}. ${items[position].name}"
        holder.label.isActivated = position == playing
    }

    override fun getItemCount(): Int = items.size
}
