package com.laguku.installer

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.laguku.installer.installer.FullAudioResolver
import com.laguku.installer.installer.MusicInstallService
import com.laguku.installer.installer.SpotifyLinkResolver
import com.laguku.installer.model.AudioFormat
import com.laguku.installer.model.InstallState
import com.laguku.installer.model.InstallTask
import com.laguku.installer.ui.LiquidGlassCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private var selectedFormat: AudioFormat = AudioFormat.FLAC
    private val formatChipViews = HashMap<AudioFormat, TextView>()

    private lateinit var rootContainer: View
    private lateinit var etSongQuery: EditText
    private lateinit var etCustomBackendUrl: EditText
    private lateinit var etSpotifyClientId: EditText
    private lateinit var etSpotifyClientSecret: EditText
    private lateinit var tvFormatProfile: TextView
    private lateinit var queueAdapter: InstallQueueAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // ForegroundService runs regardless; notification and storage permissions are optional.
    }

    private val openAudioLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        requestPermissionsIfNeeded()
        MusicInstallService.enqueueLocalRetag(this, uri)
        Snackbar.make(rootContainer, "Menambahkan tugas re-tag audio lokal...", Snackbar.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        rootContainer = findViewById(R.id.rootContainer)
        etSongQuery = findViewById(R.id.etSongQuery)
        etCustomBackendUrl = findViewById(R.id.etCustomBackendUrl)
        etSpotifyClientId = findViewById(R.id.etSpotifyClientId)
        etSpotifyClientSecret = findViewById(R.id.etSpotifyClientSecret)
        tvFormatProfile = findViewById(R.id.tvFormatProfile)
        val chipsContainer = findViewById<LinearLayout>(R.id.formatChipsContainer)
        val tvAdvancedSettingsToggle = findViewById<TextView>(R.id.tvAdvancedSettingsToggle)
        val advancedSettingsContainer = findViewById<View>(R.id.advancedSettingsContainer)
        val btnSaveBackend = findViewById<View>(R.id.btnSaveBackend)
        val btnSaveSpotifyCreds = findViewById<View>(R.id.btnSaveSpotifyCreds)
        val btnSearchCandidates = findViewById<View>(R.id.btnSearchCandidates)
        val btnLocalRetag = findViewById<View>(R.id.btnLocalRetag)
        val btnInstall = findViewById<MaterialButton>(R.id.btnInstall)
        val rvQueue = findViewById<RecyclerView>(R.id.rvInstallQueue)

        applyEdgeToEdgeInsets()
        setupFormatSelector(chipsContainer)
        setupUnifiedAdvancedSettings(
            toggle = tvAdvancedSettingsToggle,
            container = advancedSettingsContainer,
            btnSaveBackend = btnSaveBackend,
            btnSaveSpotifyCreds = btnSaveSpotifyCreds
        )

        queueAdapter = InstallQueueAdapter { task, completed ->
            openInLagukuPlayer(completed.audioUri, task.format.mimeType)
        }
        rvQueue.layoutManager = LinearLayoutManager(this)
        rvQueue.adapter = queueAdapter

        btnSearchCandidates.setOnClickListener {
            val query = etSongQuery.text?.toString()?.trim().orEmpty()
            if (query.isEmpty()) {
                Snackbar.make(rootContainer, "Ketik judul lagu untuk mencari kandidat.", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            launchCandidatePicker(query)
        }

        btnLocalRetag.setOnClickListener {
            openAudioLauncher.launch(arrayOf("audio/*"))
        }

        btnInstall.setOnClickListener {
            val rawInput = etSongQuery.text?.toString().orEmpty()
            val batchItems = rawInput.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (batchItems.isEmpty()) {
                Snackbar.make(rootContainer, "Masukkan tautan atau judul lagu terlebih dahulu.", Snackbar.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            requestPermissionsIfNeeded()
            for (item in batchItems) {
                MusicInstallService.enqueue(this, item, selectedFormat)
            }
            etSongQuery.text?.clear()
            if (batchItems.size > 1) {
                Snackbar.make(rootContainer, "${batchItems.size} lagu ditambahkan ke antrean.", Snackbar.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MusicInstallService.tasks.collect { tasks ->
                    queueAdapter.submitList(tasks)
                }
            }
        }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun setupUnifiedAdvancedSettings(
        toggle: TextView,
        container: View,
        btnSaveBackend: View,
        btnSaveSpotifyCreds: View
    ) {
        val prefs = getSharedPreferences(FullAudioResolver.PREFS_NAME, MODE_PRIVATE)
        etCustomBackendUrl.setText(prefs.getString(FullAudioResolver.KEY_CUSTOM_BACKEND_URL, "").orEmpty())
        etSpotifyClientId.setText(prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_ID, "").orEmpty())
        etSpotifyClientSecret.setText(prefs.getString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_SECRET, "").orEmpty())

        toggle.setOnClickListener {
            val expanding = container.visibility != View.VISIBLE
            container.visibility = if (expanding) View.VISIBLE else View.GONE
            toggle.text = if (expanding) {
                "Pengaturan Lanjutan (Backend & Spotify) ▾"
            } else {
                "Pengaturan Lanjutan (Backend & Spotify) ▸"
            }
        }

        btnSaveBackend.setOnClickListener {
            val url = etCustomBackendUrl.text?.toString()?.trim().orEmpty()
            prefs.edit().putString(FullAudioResolver.KEY_CUSTOM_BACKEND_URL, url).apply()
            val msg = if (url.isEmpty()) {
                "Backend kustom dikosongkan (pakai daftar default)."
            } else {
                "Backend kustom disimpan: $url"
            }
            Snackbar.make(rootContainer, msg, Snackbar.LENGTH_SHORT).show()
        }

        btnSaveSpotifyCreds.setOnClickListener {
            val cid = etSpotifyClientId.text?.toString()?.trim().orEmpty()
            val csec = etSpotifyClientSecret.text?.toString()?.trim().orEmpty()
            prefs.edit()
                .putString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_ID, cid)
                .putString(SpotifyLinkResolver.KEY_SPOTIFY_CLIENT_SECRET, csec)
                .apply()
            val msg = if (cid.isEmpty() || csec.isEmpty()) {
                "Kredensial Spotify dikosongkan (pakai jalur tanpa API key)."
            } else {
                "Kredensial Spotify Web API disimpan."
            }
            Snackbar.make(rootContainer, msg, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun launchCandidatePicker(query: String) {
        Snackbar.make(rootContainer, "Mencari 5 kandidat terbaik...", Snackbar.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val candidates = withContext(Dispatchers.IO) {
                MusicInstallService.searchCandidates(query)
            }
            if (isFinishing || isDestroyed) return@launch
            if (candidates.isEmpty()) {
                Snackbar.make(rootContainer, "Tidak ada kandidat ditemukan untuk \"$query\".", Snackbar.LENGTH_SHORT).show()
                return@launch
            }
            val labels = candidates.map { item ->
                val albumPart = if (item.album.isNotEmpty()) " (${item.album})" else ""
                "${item.artist} — ${item.title}$albumPart"
            }.toTypedArray()

            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Pilih Lagu")
                .setItems(labels) { _, which ->
                    val chosen = candidates[which]
                    requestPermissionsIfNeeded()
                    MusicInstallService.enqueue(
                        this@MainActivity,
                        "${chosen.artist} - ${chosen.title}",
                        selectedFormat
                    )
                    etSongQuery.text?.clear()
                }
                .setNegativeButton("Batal", null)
                .show()
        }
    }

    private fun handleShareIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val sharedRaw = incoming.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val extracted = FullAudioResolver.extractSharedQuery(sharedRaw) ?: return
        incoming.removeExtra(Intent.EXTRA_TEXT)
        requestPermissionsIfNeeded()
        MusicInstallService.enqueue(this, extracted, selectedFormat)
        Snackbar.make(rootContainer, "Ditambahkan dari Share Sheet: $extracted", Snackbar.LENGTH_SHORT).show()
    }

    private fun applyEdgeToEdgeInsets() {
        val baseHorizontal = (18 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(baseHorizontal, bars.top, baseHorizontal, bars.bottom)
            insets
        }
    }

    private fun setupFormatSelector(container: LinearLayout) {
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (11 * density).toInt()
        val chipSpacingPx = (8 * density).toInt()

        for (format in AudioFormat.entries) {
            val chip = TextView(this).apply {
                text = format.displayName
                textSize = 13f
                setPadding(padH, padV, padH, padV)
                minHeight = (44 * density).toInt()
                gravity = android.view.Gravity.CENTER
                setTextColor(ContextCompat.getColor(context, R.color.laguku_text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = chipSpacingPx
                }
                setOnClickListener {
                    selectedFormat = format
                    refreshFormatSelection()
                }
            }
            formatChipViews[format] = chip
            container.addView(chip)
        }
        refreshFormatSelection()
    }

    private fun refreshFormatSelection() {
        for ((format, chip) in formatChipViews) {
            val isSelected = format == selectedFormat
            chip.setBackgroundResource(
                if (isSelected) R.drawable.bg_glass_chip_selected else R.drawable.bg_glass_chip
            )
            chip.alpha = if (isSelected) 1f else 0.78f
        }
        tvFormatProfile.text = "${selectedFormat.bitrateProfile} • ${selectedFormat.containerSpec}"
    }

    private fun requestPermissionsIfNeeded() {
        val needed = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.READ_MEDIA_AUDIO)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }.filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun openInLagukuPlayer(audioUriString: String, mimeType: String) {
        val audioUri = Uri.parse(audioUriString)
        val playIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(audioUri, mimeType)
            setPackage(LAGUKU_PLAYER_PACKAGE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val canResolve = playIntent.resolveActivity(packageManager) != null
        if (!canResolve) {
            showMissingPlayerFallback()
            return
        }

        try {
            startActivity(playIntent)
        } catch (_: ActivityNotFoundException) {
            showMissingPlayerFallback()
        }
    }

    private fun showMissingPlayerFallback() {
        val msg = "Aplikasi Laguku ($LAGUKU_PLAYER_PACKAGE) belum terpasang. Berkas audio & .lrc sudah tersimpan di Music/Laguku/."
        Snackbar.make(rootContainer, msg, Snackbar.LENGTH_LONG).show()
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private class InstallQueueAdapter(
        private val onPlayClick: (InstallTask, InstallState.Completed) -> Unit
    ) : ListAdapter<InstallTask, InstallQueueAdapter.TaskViewHolder>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TaskViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_install_task, parent, false)
            return TaskViewHolder(view, onPlayClick)
        }

        override fun onBindViewHolder(holder: TaskViewHolder, position: Int) {
            holder.bind(getItem(position))
        }

        class TaskViewHolder(
            itemView: View,
            private val onPlayClick: (InstallTask, InstallState.Completed) -> Unit
        ) : RecyclerView.ViewHolder(itemView) {
            private val card = itemView.findViewById<LiquidGlassCardView>(R.id.taskCardView)
            private val tvTitle = itemView.findViewById<TextView>(R.id.tvTaskTitle)
            private val tvArtist = itemView.findViewById<TextView>(R.id.tvTaskArtist)
            private val tvBadge = itemView.findViewById<TextView>(R.id.tvTaskFormatBadge)
            private val progressFill = itemView.findViewById<View>(R.id.viewProgressFill)
            private val tvStatus = itemView.findViewById<TextView>(R.id.tvTaskStatus)
            private val tvPercent = itemView.findViewById<TextView>(R.id.tvTaskPercent)
            private val btnPlay = itemView.findViewById<MaterialButton>(R.id.btnPlayInLaguku)

            init {
                card.attachProgressFillView(progressFill)
            }

            fun bind(task: InstallTask) {
                tvTitle.text = task.title
                tvArtist.text = task.artist
                tvBadge.text = task.format.extension.uppercase()
                card.setAmbientTintColor(task.dominantColor)

                val pct = task.progressPercent.coerceIn(0, 100)
                tvPercent.text = "$pct%"
                card.setProgressFraction(pct / 100f)

                when (val state = task.state) {
                    is InstallState.Queued -> {
                        tvStatus.text = "Dalam antrean"
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.ResolvingMetadata -> {
                        tvStatus.text = "Mengambil metadata lagu..."
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.FetchingLyrics -> {
                        tvStatus.text = "Menyusun lirik 3 lapis (LRCLIB)..."
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.Downloading -> {
                        tvStatus.text = "Menyiapkan audio ${task.format.displayName}..."
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.Tagging -> {
                        tvStatus.text = "Menanamkan tag & sampul 1:1..."
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.Installing -> {
                        tvStatus.text = "Menulis ke Music/Laguku/..."
                        btnPlay.visibility = View.GONE
                    }
                    is InstallState.Completed -> {
                        tvStatus.text = "Terpasang (${state.lrcFileName})"
                        btnPlay.visibility = View.VISIBLE
                        btnPlay.setOnClickListener { onPlayClick(task, state) }
                    }
                    is InstallState.Failed -> {
                        tvStatus.text = "Gagal: ${state.reason}"
                        btnPlay.visibility = View.GONE
                    }
                }
            }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<InstallTask>() {
                override fun areItemsTheSame(oldItem: InstallTask, newItem: InstallTask): Boolean =
                    oldItem.id == newItem.id

                override fun areContentsTheSame(oldItem: InstallTask, newItem: InstallTask): Boolean =
                    oldItem == newItem
            }
        }
    }

    companion object {
        const val LAGUKU_PLAYER_PACKAGE = "com.laguku.player"
    }
}
