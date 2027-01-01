package com.pocketstream.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.TvSeriesGroup
import com.pocketstream.app.playback.LocalPlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeFragment : Fragment() {

    private lateinit var app: PocketStreamApp
    private lateinit var heroContainer: View
    private lateinit var ivHeroThumb: ImageView
    private lateinit var tvHeroTitle: TextView
    private lateinit var tvHeroMeta: TextView
    private lateinit var btnHeroPlay: Button
    private lateinit var btnHeroDetails: Button
    private lateinit var rowsContainer: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        app = requireActivity().application as PocketStreamApp

        heroContainer = view.findViewById(R.id.heroContainer)
        ivHeroThumb = view.findViewById(R.id.ivHeroThumb)
        tvHeroTitle = view.findViewById(R.id.tvHeroTitle)
        tvHeroMeta = view.findViewById(R.id.tvHeroMeta)
        btnHeroPlay = view.findViewById(R.id.btnHeroPlay)
        btnHeroDetails = view.findViewById(R.id.btnHeroDetails)
        rowsContainer = view.findViewById(R.id.rowsContainer)

        viewLifecycleOwner.lifecycleScope.launch {
            app.repository.libraryVersion.collect {
                refreshHome()
            }
        }
    }

    private suspend fun refreshHome() {
        val data = withContext(Dispatchers.IO) {
            val cw = app.repository.getContinueWatching(limit = 20)
            val recent = app.repository.getRecentlyAdded(20)
            val movies = app.repository.getMovies()
            val series = app.repository.getTvSeriesGroups()
            val favs = app.repository.getFavorites()
            val unknown = app.repository.getUnknownVideos()
            HomeSnapshot(cw, recent, movies, series, favs, unknown)
        }
        if (!isAdded) return

        val featured = data.continueWatching.firstOrNull()?.media
            ?: data.recent.firstOrNull()
            ?: data.movies.firstOrNull()
            ?: data.series.firstOrNull()?.seasons?.values?.firstOrNull()?.firstOrNull()

        if (featured != null) {
            heroContainer.visibility = View.VISIBLE
            tvHeroTitle.text = featured.title
            tvHeroMeta.text = MediaCardAdapter.formatMeta(featured)
            viewLifecycleOwner.lifecycleScope.launch {
                val bmp = app.thumbnailManager.getThumbnailBitmap(featured)
                if (isAdded) ivHeroThumb.setImageBitmap(bmp)
            }
            btnHeroPlay.setOnClickListener {
                startActivity(
                    Intent(requireContext(), LocalPlayerActivity::class.java)
                        .putExtra(LocalPlayerActivity.EXTRA_MEDIA_ID, featured.id)
                )
            }
            btnHeroDetails.setOnClickListener {
                MediaDialogs.showMediaDetail(requireContext(), app, viewLifecycleOwner.lifecycleScope, featured)
            }
        } else {
            heroContainer.visibility = View.GONE
        }

        rowsContainer.removeAllViews()

        if (data.continueWatching.isNotEmpty()) {
            addMediaRow(
                "Continue Watching",
                data.continueWatching.map { MediaDisplayCard(it.media, it.history.progressPercent) }
            )
        }
        if (data.recent.isNotEmpty()) {
            addMediaRow("Recently Added", data.recent.map { MediaDisplayCard(it) })
        }
        if (data.movies.isNotEmpty()) {
            addMediaRow("Movies", data.movies.map { MediaDisplayCard(it) })
        }
        if (data.series.isNotEmpty()) {
            addSeriesRow("TV Shows", data.series)
        }
        if (data.favorites.isNotEmpty()) {
            addMediaRow("Favorites", data.favorites.map { MediaDisplayCard(it) })
        }

        // Genre-based rows when genres are available locally
        val byGenre = data.movies.filter { !it.genre.isNullOrBlank() }.groupBy { it.genre!! }
        for ((genre, list) in byGenre) {
            addMediaRow(genre, list.map { MediaDisplayCard(it) })
        }

        if (data.unknown.isNotEmpty()) {
            addMediaRow("Unknown Videos (Tap to Classify)", data.unknown.map { MediaDisplayCard(it) })
        }
    }

    private fun addMediaRow(title: String, cards: List<MediaDisplayCard>) {
        val rowView = layoutInflater.inflate(R.layout.item_row_section, rowsContainer, false)
        rowView.findViewById<TextView>(R.id.tvSectionTitle).text = title
        val rv = rowView.findViewById<RecyclerView>(R.id.rvRowItems)
        rv.layoutManager = LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false)
        val adapter = MediaCardAdapter(viewLifecycleOwner.lifecycleScope, app.thumbnailManager) { item ->
            MediaDialogs.showMediaDetail(requireContext(), app, viewLifecycleOwner.lifecycleScope, item)
        }
        rv.adapter = adapter
        adapter.submitList(cards)
        rowsContainer.addView(rowView)
    }

    private fun addSeriesRow(title: String, groups: List<TvSeriesGroup>) {
        val rowView = layoutInflater.inflate(R.layout.item_row_section, rowsContainer, false)
        rowView.findViewById<TextView>(R.id.tvSectionTitle).text = title
        val rv = rowView.findViewById<RecyclerView>(R.id.rvRowItems)
        rv.layoutManager = LinearLayoutManager(requireContext(), RecyclerView.HORIZONTAL, false)
        val adapter = SeriesCardAdapter(viewLifecycleOwner.lifecycleScope, app.thumbnailManager) { group ->
            MediaDialogs.showSeriesDetail(requireContext(), app, viewLifecycleOwner.lifecycleScope, group)
        }
        rv.adapter = adapter
        adapter.submitList(groups)
        rowsContainer.addView(rowView)
    }

    private data class HomeSnapshot(
        val continueWatching: List<com.pocketstream.app.model.ContinueWatchingItem>,
        val recent: List<MediaItem>,
        val movies: List<MediaItem>,
        val series: List<TvSeriesGroup>,
        val favorites: List<MediaItem>,
        val unknown: List<MediaItem>
    )
}
