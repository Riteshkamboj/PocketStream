package com.pocketstream.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pocketstream.app.R
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.TvSeriesGroup
import com.pocketstream.app.thumbnails.ThumbnailManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

data class MediaDisplayCard(
    val item: MediaItem,
    val progressPercent: Int = 0
)

data class HomeSection(
    val title: String,
    val mediaCards: List<MediaDisplayCard> = emptyList(),
    val seriesCards: List<TvSeriesGroup> = emptyList()
)

class MediaCardAdapter(
    private val scope: CoroutineScope,
    private val thumbnailManager: ThumbnailManager,
    private val matchParentWidth: Boolean = false,
    private val onClick: (MediaItem) -> Unit
) : RecyclerView.Adapter<MediaCardAdapter.VH>() {

    private var items: List<MediaDisplayCard> = emptyList()

    fun submitList(list: List<MediaDisplayCard>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivThumb)
        val tvBadge: TextView = view.findViewById(R.id.tvBadge)
        val progress: ProgressBar = view.findViewById(R.id.progressWatched)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvMeta: TextView = view.findViewById(R.id.tvMeta)
        var thumbJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_media_card, parent, false)
        if (matchParentWidth) {
            v.layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = (6 * parent.resources.displayMetrics.density).toInt()
                setMargins(m, m, m, m)
            }
        }
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val card = items[position]
        val item = card.item
        holder.thumbJob?.cancel()
        holder.ivThumb.setImageDrawable(null)

        holder.tvTitle.text = item.title
        holder.tvMeta.text = formatMeta(item)

        val badgeText = item.resolutionLabel.ifBlank { item.episodeCode }
        if (badgeText.isNotBlank()) {
            holder.tvBadge.visibility = View.VISIBLE
            holder.tvBadge.text = badgeText
        } else {
            holder.tvBadge.visibility = View.GONE
        }

        if (card.progressPercent > 0) {
            holder.progress.visibility = View.VISIBLE
            holder.progress.progress = card.progressPercent
        } else {
            holder.progress.visibility = View.GONE
        }

        holder.thumbJob = scope.launch {
            val bmp = thumbnailManager.getThumbnailBitmap(item)
            holder.ivThumb.setImageBitmap(bmp)
        }

        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun onViewRecycled(holder: VH) {
        holder.thumbJob?.cancel()
        holder.thumbJob = null
        super.onViewRecycled(holder)
    }

    companion object {
        fun formatMeta(item: MediaItem): String {
            val parts = mutableListOf<String>()
            item.releaseYear?.let { parts += it.toString() }
            if (item.durationLabel.isNotBlank()) parts += item.durationLabel
            item.genre?.let { parts += it }
            return if (parts.isEmpty()) item.fileName else parts.joinToString(" • ")
        }
    }
}

class SeriesCardAdapter(
    private val scope: CoroutineScope,
    private val thumbnailManager: ThumbnailManager,
    private val matchParentWidth: Boolean = false,
    private val onClick: (TvSeriesGroup) -> Unit
) : RecyclerView.Adapter<SeriesCardAdapter.VH>() {

    private var items: List<TvSeriesGroup> = emptyList()

    fun submitList(list: List<TvSeriesGroup>) {
        items = list
        notifyDataSetChanged()
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivThumb)
        val tvBadge: TextView = view.findViewById(R.id.tvBadge)
        val tvTitle: TextView = view.findViewById(R.id.tvTitle)
        val tvMeta: TextView = view.findViewById(R.id.tvMeta)
        var thumbJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_media_card, parent, false)
        if (matchParentWidth) {
            v.layoutParams = ViewGroup.MarginLayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = (6 * parent.resources.displayMetrics.density).toInt()
                setMargins(m, m, m, m)
            }
        }
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val group = items[position]
        holder.thumbJob?.cancel()
        holder.ivThumb.setImageDrawable(null)
        holder.tvTitle.text = group.seriesName
        val seasonsText = "${group.seasons.size} Season${if (group.seasons.size == 1) "" else "s"}"
        holder.tvBadge.visibility = View.VISIBLE
        holder.tvBadge.text = seasonsText
        holder.tvMeta.text = "${group.totalEpisodes} Episodes" + (group.genre?.let { " • $it" } ?: "")

        val repEp = group.seasons.values.firstOrNull()?.firstOrNull()
        if (repEp != null) {
            holder.thumbJob = scope.launch {
                val bmp = thumbnailManager.getThumbnailBitmap(repEp)
                holder.ivThumb.setImageBitmap(bmp)
            }
        }
        holder.itemView.setOnClickListener { onClick(group) }
    }

    override fun onViewRecycled(holder: VH) {
        holder.thumbJob?.cancel()
        holder.thumbJob = null
        super.onViewRecycled(holder)
    }
}
