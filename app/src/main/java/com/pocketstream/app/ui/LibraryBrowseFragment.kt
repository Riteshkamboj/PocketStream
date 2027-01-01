package com.pocketstream.app.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.pocketstream.app.PocketStreamApp
import com.pocketstream.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LibraryBrowseFragment : Fragment() {

    enum class Mode { MOVIES, SERIES }

    companion object {
        private const val ARG_MODE = "arg_mode"
        fun newInstance(mode: Mode): LibraryBrowseFragment = LibraryBrowseFragment().apply {
            arguments = Bundle().apply { putString(ARG_MODE, mode.name) }
        }
    }

    private lateinit var app: PocketStreamApp
    private lateinit var etSearch: EditText
    private lateinit var chipGroup: ChipGroup
    private lateinit var tvEmpty: TextView
    private lateinit var rvGrid: RecyclerView

    private var mode: Mode = Mode.MOVIES
    private var subFilter: String = "ALL"
    private var queryText: String = ""

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_library_browse, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        app = requireActivity().application as PocketStreamApp
        mode = Mode.valueOf(arguments?.getString(ARG_MODE) ?: Mode.MOVIES.name)

        etSearch = view.findViewById(R.id.etSearch)
        chipGroup = view.findViewById(R.id.chipFilterGroup)
        tvEmpty = view.findViewById(R.id.tvEmptyState)
        rvGrid = view.findViewById(R.id.rvGrid)
        rvGrid.layoutManager = GridLayoutManager(requireContext(), 2)

        setupChips()

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                queryText = s?.toString() ?: ""
                viewLifecycleOwner.lifecycleScope.launch { refreshGrid() }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        viewLifecycleOwner.lifecycleScope.launch {
            app.repository.libraryVersion.collect {
                refreshGrid()
            }
        }
    }

    private fun setupChips() {
        chipGroup.removeAllViews()
        val chips = if (mode == Mode.MOVIES) {
            listOf(
                "ALL" to "Movies",
                "CONTINUE" to "Continue Watching",
                "RECENT" to "Recently Added",
                "FAVORITES" to "Favorites",
                "UNKNOWN" to "Unknown"
            )
        } else {
            listOf(
                "ALL" to "All TV Shows",
                "FAVORITES" to "Favorite Episodes"
            )
        }

        chips.forEachIndexed { idx, (key, label) ->
            val chip = Chip(requireContext()).apply {
                text = label
                isCheckable = true
                isChecked = (idx == 0)
                setOnClickListener {
                    subFilter = key
                    for (i in 0 until chipGroup.childCount) {
                        val c = chipGroup.getChildAt(i) as? Chip
                        c?.isChecked = (c === this)
                    }
                    viewLifecycleOwner.lifecycleScope.launch { refreshGrid() }
                }
            }
            chipGroup.addView(chip)
        }
    }

    private suspend fun refreshGrid() {
        if (!isAdded) return
        val q = queryText.trim()

        if (mode == Mode.SERIES && subFilter == "ALL") {
            val series = withContext(Dispatchers.IO) {
                app.repository.getTvSeriesGroups().filter {
                    q.isEmpty() || it.seriesName.contains(q, ignoreCase = true) ||
                        (it.genre?.contains(q, ignoreCase = true) == true)
                }
            }
            if (!isAdded) return
            tvEmpty.visibility = if (series.isEmpty()) View.VISIBLE else View.GONE
            val adapter = SeriesCardAdapter(
                viewLifecycleOwner.lifecycleScope,
                app.thumbnailManager,
                matchParentWidth = true
            ) { group ->
                MediaDialogs.showSeriesDetail(requireContext(), app, viewLifecycleOwner.lifecycleScope, group)
            }
            rvGrid.adapter = adapter
            adapter.submitList(series)
            return
        }

        val items = withContext(Dispatchers.IO) {
            val base = when (subFilter) {
                "CONTINUE" -> app.repository.getContinueWatching(limit = 50)
                    .map { MediaDisplayCard(it.media, it.history.progressPercent) }
                "RECENT" -> app.repository.getRecentlyAdded(50).map { MediaDisplayCard(it) }
                "FAVORITES" -> app.repository.getFavorites().map { MediaDisplayCard(it) }
                "UNKNOWN" -> app.repository.getUnknownVideos().map { MediaDisplayCard(it) }
                else -> app.repository.getMovies().map { MediaDisplayCard(it) }
            }
            if (q.isEmpty()) base else base.filter {
                it.item.title.contains(q, ignoreCase = true) ||
                    (it.item.genre?.contains(q, ignoreCase = true) == true) ||
                    (it.item.seriesName?.contains(q, ignoreCase = true) == true)
            }
        }
        if (!isAdded) return
        tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val adapter = MediaCardAdapter(
            viewLifecycleOwner.lifecycleScope,
            app.thumbnailManager,
            matchParentWidth = true
        ) { media ->
            MediaDialogs.showMediaDetail(requireContext(), app, viewLifecycleOwner.lifecycleScope, media)
        }
        rvGrid.adapter = adapter
        adapter.submitList(items)
    }
}
