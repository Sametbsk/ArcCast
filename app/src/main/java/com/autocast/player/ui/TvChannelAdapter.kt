package com.autocast.player.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.autocast.player.R
import com.autocast.player.databinding.ItemTvChannelBinding
import com.autocast.player.tv.TvChannel

class TvChannelAdapter(
    private val onChannelClick: (TvChannel) -> Unit,
    private val onChannelLongClick: (TvChannel) -> Unit,
    private val onFavoriteClick: (TvChannel) -> Unit
) : ListAdapter<TvChannel, TvChannelAdapter.ChannelViewHolder>(DIFF) {

    private var favoriteIds: Set<String> = emptySet()
    private var activeChannelId: String? = null

    fun updateMeta(favorites: Set<String>, activeId: String?) {
        val prevFav = favoriteIds
        val prevActive = activeChannelId
        favoriteIds = favorites
        activeChannelId = activeId
        if (prevFav != favorites || prevActive != activeId) {
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemTvChannelBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ChannelViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class ChannelViewHolder(
        private val binding: ItemTvChannelBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(channel: TvChannel) {
            val ctx = binding.root.context
            val isActive = channel.id == activeChannelId
            val isFav = favoriteIds.contains(channel.id)

            binding.tvChannelName.text = channel.name
            binding.tvChannelCategory.text = channel.category

            val dotColor = ContextCompat.getColor(
                ctx,
                if (isActive) R.color.status_connected else R.color.status_idle
            )
            binding.channelStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
            binding.tvChannelPlayingBadge.visibility = if (isActive) View.VISIBLE else View.GONE

            binding.btnFavoriteChannel.setImageResource(
                if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            val starTint = ContextCompat.getColor(
                ctx,
                if (isFav) R.color.status_connected else R.color.text_muted
            )
            binding.btnFavoriteChannel.imageTintList = ColorStateList.valueOf(starTint)

            binding.root.setOnClickListener { onChannelClick(channel) }
            binding.root.setOnLongClickListener {
                onChannelLongClick(channel)
                true
            }
            binding.btnFavoriteChannel.setOnClickListener { onFavoriteClick(channel) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TvChannel>() {
            override fun areItemsTheSame(oldItem: TvChannel, newItem: TvChannel): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: TvChannel, newItem: TvChannel): Boolean =
                oldItem == newItem
        }
    }
}
