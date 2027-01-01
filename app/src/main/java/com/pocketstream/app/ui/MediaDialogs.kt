package com.pocketstream.app.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import com.pocketstream.app.model.MediaItem
import com.pocketstream.app.model.MediaType
import com.pocketstream.app.model.TvSeriesGroup
import com.pocketstream.app.playback.LocalPlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

object MediaDialogs {

    fun showMediaDetail(
        context: Context,
        app: PocketStreamApp,
        scope: CoroutineScope,
        media: MediaItem
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_media_detail, null)
        val ivPoster = view.findViewById<ImageView>(R.id.ivDetailPoster)
        val tvTitle = view.findViewById<TextView>(R.id.tvDetailTitle)
        val tvMeta = view.findViewById<TextView>(R.id.tvDetailMeta)
        val tvWarning = view.findViewById<TextView>(R.id.tvDetailWarning)
        val tvPath = view.findViewById<TextView>(R.id.tvDetailPath)
        val btnPlay = view.findViewById<Button>(R.id.btnDetailPlay)
        val btnFav = view.findViewById<Button>(R.id.btnDetailFavorite)
        val btnEdit = view.findViewById<Button>(R.id.btnDetailEdit)

        tvTitle.text = media.title
        val subs = app.repository.getSubtitlesForMedia(media.id)
        val metaParts = mutableListOf<String>()
        metaParts += media.mediaType.name
        media.releaseYear?.let { metaParts += it.toString() }
        if (media.durationLabel.isNotBlank()) metaParts += media.durationLabel
        if (media.resolutionLabel.isNotBlank()) metaParts += media.resolutionLabel
        media.genre?.let { metaParts += it }
        if (subs.isNotEmpty()) metaParts += "${subs.size} Subtitle(s)"
        tvMeta.text = metaParts.joinToString(" • ")

        if (!media.isSupportedByDevice && !media.supportWarning.isNullOrBlank()) {
            tvWarning.visibility = View.VISIBLE
            tvWarning.text = media.supportWarning
        } else {
            tvWarning.visibility = View.GONE
        }

        val codecLine = listOfNotNull(media.videoCodec, media.audioCodec).joinToString(" / ")
        tvPath.text = "${media.relativePath}\n${formatBytes(media.sizeBytes)}" +
            if (codecLine.isNotBlank()) " • $codecLine" else ""

        var isFav = media.isFavorite
        btnFav.text = if (isFav) "Unfavorite" else "Favorite"

        scope.launch {
            ivPoster.setImageBitmap(app.thumbnailManager.getThumbnailBitmap(media))
        }

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setNegativeButton("Close", null)
            .create()

        btnPlay.setOnClickListener {
            dialog.dismiss()
            val intent = Intent(context, LocalPlayerActivity::class.java)
                .putExtra(LocalPlayerActivity.EXTRA_MEDIA_ID, media.id)
            context.startActivity(intent)
        }

        btnFav.setOnClickListener {
            isFav = !isFav
            app.repository.setFavorite(media.id, isFav)
            btnFav.text = if (isFav) "Unfavorite" else "Favorite"
        }

        btnEdit.setOnClickListener {
            dialog.dismiss()
            showEditClassificationDialog(context, app, media)
        }

        dialog.show()
    }

    fun showEditClassificationDialog(
        context: Context,
        app: PocketStreamApp,
        media: MediaItem
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_edit_classification, null)
        val spinnerType = view.findViewById<Spinner>(R.id.spinnerEditType)
        val etTitle = view.findViewById<EditText>(R.id.etEditTitle)
        val etSeries = view.findViewById<EditText>(R.id.etEditSeries)
        val etSeason = view.findViewById<EditText>(R.id.etEditSeason)
        val etEpisode = view.findViewById<EditText>(R.id.etEditEpisode)
        val etYear = view.findViewById<EditText>(R.id.etEditYear)
        val etGenre = view.findViewById<EditText>(R.id.etEditGenre)

        val types = listOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.UNKNOWN)
        spinnerType.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            types.map { it.name }
        )
        spinnerType.setSelection(types.indexOf(media.mediaType).coerceAtLeast(0))

        etTitle.setText(media.title)
        etSeries.setText(media.seriesName ?: "")
        etSeason.setText(media.seasonNumber?.toString() ?: "")
        etEpisode.setText(media.episodeNumber?.toString() ?: "")
        etYear.setText(media.releaseYear?.toString() ?: "")
        etGenre.setText(media.genre ?: "")

        AlertDialog.Builder(context)
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val chosenType = types[spinnerType.selectedItemPosition]
                app.repository.updateManualClassification(
                    mediaId = media.id,
                    title = etTitle.text.toString().ifBlank { media.title },
                    mediaType = chosenType,
                    seriesName = etSeries.text.toString(),
                    seasonNumber = etSeason.text.toString().toIntOrNull(),
                    episodeNumber = etEpisode.text.toString().toIntOrNull(),
                    releaseYear = etYear.text.toString().toIntOrNull(),
                    genre = etGenre.text.toString()
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showSeriesDetail(
        context: Context,
        app: PocketStreamApp,
        scope: CoroutineScope,
        series: TvSeriesGroup
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_series_detail, null)
        val tvTitle = view.findViewById<TextView>(R.id.tvSeriesTitle)
        val tvInfo = view.findViewById<TextView>(R.id.tvSeriesInfo)
        val spinnerSeasons = view.findViewById<Spinner>(R.id.spinnerSeasons)
        val rvEpisodes = view.findViewById<RecyclerView>(R.id.rvEpisodes)

        tvTitle.text = series.seriesName
        tvInfo.text = "${series.seasons.size} Seasons • ${series.totalEpisodes} Episodes"

        val seasonNumbers = series.seasons.keys.toList()
        spinnerSeasons.adapter = ArrayAdapter(
            context,
            android.R.layout.simple_spinner_dropdown_item,
            seasonNumbers.map { "Season $it" }
        )

        val dialog = AlertDialog.Builder(context)
            .setView(view)
            .setNegativeButton("Close", null)
            .create()

        val epAdapter = MediaCardAdapter(scope, app.thumbnailManager, matchParentWidth = true) { ep ->
            dialog.dismiss()
            showMediaDetail(context, app, scope, ep)
        }
        rvEpisodes.layoutManager = LinearLayoutManager(context)
        rvEpisodes.adapter = epAdapter

        spinnerSeasons.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                val seasonNum = seasonNumbers.getOrNull(position) ?: return
                val eps = series.seasons[seasonNum].orEmpty()
                epAdapter.submitList(eps.map {
                    val hist = app.repository.getPlaybackHistory(it.id)
                    MediaDisplayCard(it, hist?.progressPercent ?: 0)
                })
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        dialog.show()
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }
}
