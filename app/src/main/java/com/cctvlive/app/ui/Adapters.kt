package com.cctvlive.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.cctvlive.app.R
import com.cctvlive.app.data.model.ChannelConfig
import com.cctvlive.app.databinding.ItemChannelBinding
import com.cctvlive.app.databinding.ItemSourceBinding

/** 左侧抽屉的频道列表。 */
class ChannelAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<ChannelAdapter.Holder>() {
    private var items: List<ChannelConfig> = emptyList()
    private var currentIndex = -1

    class Holder(val binding: ItemChannelBinding) : RecyclerView.ViewHolder(binding.root)

    fun submit(list: List<ChannelConfig>, current: Int) {
        if (list !== items) {
            items = list
            currentIndex = current
            notifyDataSetChanged()
        } else if (current != currentIndex) {
            val old = currentIndex
            currentIndex = current
            if (old in items.indices) notifyItemChanged(old, PAYLOAD_ACTIVE)
            if (current in items.indices) notifyItemChanged(current, PAYLOAD_ACTIVE)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(ItemChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        holder.binding.root.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onClick(position)
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.binding.tvNumber.text = item.safeNumber
        holder.binding.tvName.text = Labels.channel(holder.binding.root.context, item)
        holder.binding.root.isActivated = position == currentIndex
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
        } else {
            holder.binding.root.isActivated = position == currentIndex
        }
    }

    private companion object {
        const val PAYLOAD_ACTIVE = "active"
    }
}

/** 状态栏上的一条备选线路标签。 */
data class SourceChip(val key: String, val label: String, val available: Boolean, val testing: Boolean)

class SourceChipAdapter(private val onClick: (String) -> Unit) :
    ListAdapter<SourceChip, SourceChipAdapter.Holder>(DIFF) {

    class Holder(val binding: ItemSourceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val holder = Holder(ItemSourceBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        holder.binding.root.setOnClickListener {
            val position = holder.bindingAdapterPosition
            if (position != RecyclerView.NO_POSITION) onClick(getItem(position).key)
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val chip = getItem(position)
        val view = holder.binding.tvChip
        view.text = chip.label
        val color = when {
            chip.available -> R.color.text_primary
            chip.testing -> R.color.text_secondary
            else -> R.color.text_disabled
        }
        view.setTextColor(ContextCompat.getColor(view.context, color))
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<SourceChip>() {
            override fun areItemsTheSame(oldItem: SourceChip, newItem: SourceChip) = oldItem.key == newItem.key
            override fun areContentsTheSame(oldItem: SourceChip, newItem: SourceChip) = oldItem == newItem
        }
    }
}
