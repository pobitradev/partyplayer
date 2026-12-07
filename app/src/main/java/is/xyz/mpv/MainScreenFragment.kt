package `is`.xyz.mpv

import `is`.xyz.filepicker.DocumentPickerFragment
import `is`.xyz.mpv.preferences.PreferenceActivity
import `is`.xyz.mpv.databinding.FragmentMainScreenBinding
import `is`.xyz.mpv.databinding.ItemContinueHomeBinding
import `is`.xyz.mpv.databinding.ItemFolderHomeBinding
import `is`.xyz.mpv.databinding.ItemVideoHomeBinding
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.preference.PreferenceManager
import android.provider.MediaStore
import android.util.Log
import android.util.LruCache
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale
import java.util.concurrent.Executors

class MainScreenFragment : Fragment(R.layout.fragment_main_screen) {
    private lateinit var binding: FragmentMainScreenBinding

    private lateinit var documentTreeOpener: ActivityResultLauncher<Uri?>
    private lateinit var filePickerLauncher: ActivityResultLauncher<Intent>
    private lateinit var playerLauncher: ActivityResultLauncher<Intent>
    private lateinit var videoPermissionLauncher: ActivityResultLauncher<String>

    private var firstRun = false
    private var returningFromPlayer = false

    private var prev = ""
    private var prevData: String? = null
    private var lastPath = ""

    // --- v1.1 home: video library -------------------------------------------
    // RecyclerView is already on the classpath (upstream file picker uses it).
    private enum class ViewMode { ALL, FOLDERS, FOLDER }

    private data class VideoItem(
        val id: Long,
        val title: String,
        /** MediaStore duration, milliseconds. */
        val durationMs: Long,
        val uri: Uri,
        /** MediaStore bucket (folder) display name. */
        val folder: String,
        val dateAdded: Long
    )

    private data class FolderItem(val name: String, val count: Int, val cover: VideoItem)

    private data class ResumeRow(val entry: ResumeStore.ResumeEntry, val video: VideoItem)

    private val scanExecutor = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }

    private var allVideos: List<VideoItem> = emptyList()
    private var viewMode = ViewMode.ALL
    private var currentFolder: String? = null

    private val continueAdapter = ContinueAdapter()
    private val videoAdapter = VideoAdapter()
    private val folderAdapter = FolderAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        firstRun = savedInstanceState == null

        videoPermissionLauncher =
            registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (granted)
                    refreshLibrary()
                updatePermissionUI()
            }

        documentTreeOpener = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
            it?.let { root ->
                requireContext().contentResolver.takePersistableUriPermission(
                    root, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                saveChoice("doc", root.toString())

                val i = Intent(context, FilePickerActivity::class.java)
                i.putExtra("skip", FilePickerActivity.DOC_PICKER)
                i.putExtra("root", root.toString())
                i.putExtra("allow_dir", true)
                filePickerLauncher.launch(i)
            }
        }
        filePickerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode != Activity.RESULT_OK) {
                return@registerForActivityResult
            }
            it.data?.getStringExtra("last_path")?.let { path ->
                lastPath = path
            }
            it.data?.getStringExtra("path")?.let { path ->
                playFile(path)
                return@registerForActivityResult
            }
            it.data?.getStringArrayExtra("paths")?.let { paths ->
                // need to convert to playlist at this point
                if (paths.size == 1) {
                    playFile(paths[0])
                } else {
                    val memoryUri = Utils.makeMemoryPlaylist(paths.asIterable())
                    playFile(memoryUri)
                }
            }
        }
        playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // we don't care about the result but remember that we've been here
            returningFromPlayer = true
            Log.v(TAG, "returned from player ($it)")
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding = FragmentMainScreenBinding.bind(view)

        Utils.handleInsetsAsPadding(binding.root)

        binding.docBtn.setOnClickListener {
            try {
                documentTreeOpener.launch(null)
            } catch (e: ActivityNotFoundException) {
                // Android TV doesn't come with a document picker and certain versions just throw
                // instead of handling this gracefully
                binding.docBtn.isEnabled = false
            }
        }
        binding.urlBtn.setOnClickListener {
            saveChoice("url")
            val helper = Utils.OpenUrlDialog(requireContext())
            with (helper) {
                builder.setPositiveButton(R.string.dialog_ok) { _, _ ->
                    playFile(helper.text)
                }
                builder.setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
                create().show()
            }
        }
        binding.filepickerBtn.setOnClickListener {
            saveChoice("file")
            val i = Intent(context, FilePickerActivity::class.java)
            i.putExtra("skip", FilePickerActivity.FILE_PICKER)
            i.putExtra("allow_dir", true)
            if (lastPath != "")
                i.putExtra("default_path", lastPath)
            filePickerLauncher.launch(i)
        }
        binding.settingsBtn.setOnClickListener {
            saveChoice("") // will reset
            startActivity(Intent(context, PreferenceActivity::class.java))
        }

        if (BuildConfig.DEBUG) {
            binding.settingsBtn.setOnLongClickListener { showDebugMenu(); true }
        }

        // --- v1.1 home wiring ---
        binding.continueList.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.continueList.adapter = continueAdapter
        binding.videoGrid.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.videoGrid.adapter = videoAdapter

        // Watch Together is v1.2 — UI only in v1.1, no room logic.
        binding.createPartyBtn.setOnClickListener { showPartySoon() }
        binding.joinRoomBtn.setOnClickListener { showPartySoon() }

        binding.foldersBtn.setOnClickListener {
            when (viewMode) {
                ViewMode.ALL -> viewMode = ViewMode.FOLDERS
                ViewMode.FOLDERS -> viewMode = ViewMode.ALL
                ViewMode.FOLDER -> viewMode = ViewMode.FOLDERS
            }
            updateVideoSection()
        }
        binding.permissionNote.setOnClickListener { requestVideoPermission() }

        updatePermissionUI()
        if (!hasVideoPermission() && !hasRememberedChoice()) {
            // First run with nothing to restore: ask once so the library can fill in.
            // (Skipped when a remembered choice exists — restoreChoice in onResume
            // launches the file picker, and two permission/picker flows must not overlap.)
            requestVideoPermission()
        }

        onConfigurationChanged(view.resources.configuration)
    }

    private fun showDebugMenu() {
        assert(BuildConfig.DEBUG)
        val context = requireContext()
        with (AlertDialog.Builder(context)) {
            setItems(DEBUG_ACTIVITIES) { dialog, idx ->
                dialog.dismiss()
                val intent = Intent(Intent.ACTION_MAIN)
                intent.setClassName(context, "${context.packageName}.${DEBUG_ACTIVITIES[idx]}")
                startActivity(intent)
            }
            create().show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // phone screens are too small to show the action buttons alongside the logo
        if (!Utils.isXLargeTablet(requireContext())) {
            binding.logo.isVisible = newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE
        }
    }

    override fun onResume() {
        super.onResume()
        if (firstRun) {
            restoreChoice()
        } else if (returningFromPlayer) {
            restoreChoice(prev, prevData)
        }
        firstRun = false
        returningFromPlayer = false
        // Lists refresh every time we come back (e.g. after watching a video).
        refreshLibrary()
    }

    override fun onDestroy() {
        scanExecutor.shutdownNow()
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun saveChoice(type: String, data: String? = null) {
        if (prev != type)
            lastPath = ""
        prev = type
        prevData = data

        if (!binding.switch1.isChecked)
            return
        binding.switch1.isChecked = false
        with (PreferenceManager.getDefaultSharedPreferences(requireContext()).edit()) {
            putString("MainScreenFragment_remember", type)
            if (data == null)
                remove("MainScreenFragment_remember_data")
            else
                putString("MainScreenFragment_remember_data", data)
            commit()
        }
    }

    private fun restoreChoice() {
        with (PreferenceManager.getDefaultSharedPreferences(requireContext())) {
            restoreChoice(
                getString("MainScreenFragment_remember", "") ?: "",
                getString("MainScreenFragment_remember_data", "")
            )
        }
    }

    private fun restoreChoice(type: String, data: String?) {
        when (type) {
            "doc" -> {
                val uri = Uri.parse(data)
                // check that we can still access the folder
                if (!DocumentPickerFragment.isTreeUsable(requireContext(), uri))
                    return

                saveChoice(type, data)

                val i = Intent(context, FilePickerActivity::class.java)
                i.putExtra("skip", FilePickerActivity.DOC_PICKER)
                i.putExtra("root", uri.toString())
                i.putExtra("allow_dir", true)
                if (lastPath != "")
                    i.putExtra("default_path", lastPath)
                filePickerLauncher.launch(i)
            }
            "url" -> binding.urlBtn.callOnClick()
            "file" -> binding.filepickerBtn.callOnClick()
        }
    }

    private fun playFile(filepath: String) {
        val i: Intent
        if (filepath.startsWith("content://")) {
            i = Intent(Intent.ACTION_VIEW, Uri.parse(filepath))
        } else {
            i = Intent()
            // if we pass 'filepath' it will go directly to mpv without any processing
            i.putExtra("filepath", filepath)
        }
        i.setClass(requireContext(), MPVActivity::class.java)
        playerLauncher.launch(i)
    }

    // --- v1.1 home: permissions ----------------------------------------------

    private fun videoPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.READ_MEDIA_VIDEO
        else
            Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasVideoPermission(): Boolean =
        ContextCompat.checkSelfPermission(requireContext(), videoPermission()) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestVideoPermission() {
        videoPermissionLauncher.launch(videoPermission())
    }

    private fun hasRememberedChoice(): Boolean {
        val remembered = PreferenceManager.getDefaultSharedPreferences(requireContext())
            .getString("MainScreenFragment_remember", "") ?: ""
        return remembered.isNotEmpty()
    }

    /** Denied => library sections hide, the Open row + explanatory note stay. Never crashes. */
    private fun updatePermissionUI() {
        val granted = hasVideoPermission()
        binding.permissionNote.isVisible = !granted
        binding.continueSection.isVisible = granted
        binding.videosSection.isVisible = granted
    }

    private fun showPartySoon() {
        Toast.makeText(requireContext(), R.string.home_party_v12, Toast.LENGTH_SHORT).show()
    }

    // --- v1.1 home: library scan ----------------------------------------------

    private fun refreshLibrary() {
        updatePermissionUI()
        if (!hasVideoPermission())
            return
        val view = view ?: return
        val appContext = requireContext().applicationContext
        scanExecutor.execute {
            val videos = scanVideos(appContext)
            val rows = ResumeStore.load(appContext).mapNotNull { entry ->
                val match = videos.firstOrNull { it.uri.toString() == entry.path }
                if (match != null) ResumeRow(entry, match)
                else resolveResumeEntry(appContext, entry)
            }
            view.post {
                if (!isAdded)
                    return@post
                allVideos = videos
                continueAdapter.submit(rows)
                binding.continueEmpty.isVisible = rows.isEmpty()
                binding.continueList.isVisible = rows.isNotEmpty()
                updateVideoSection()
            }
        }
    }

    /** All videos on the device, newest first. Runs off the main thread. */
    private fun scanVideos(context: Context): List<VideoItem> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED
        )
        val out = ArrayList<VideoItem>()
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, null, null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val bucketCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    out.add(VideoItem(
                        id,
                        c.getString(nameCol) ?: "Video $id",
                        c.getLong(durCol),
                        uri,
                        c.getString(bucketCol) ?: "Other",
                        c.getLong(dateCol)
                    ))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore scan failed", e)
        }
        return out
    }

    /**
     * A resume entry whose file is no longer in MediaStore (deleted/moved, or opened
     * through a document tree). We can still show it if its content:// URI resolves
     * to a display name; otherwise the entry is dropped from the row.
     */
    private fun resolveResumeEntry(context: Context, entry: ResumeStore.ResumeEntry): ResumeRow? {
        val uri = Uri.parse(entry.path)
        if (uri.scheme != "content")
            return null
        return try {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0) ?: entry.path.substringAfterLast('/')
                    // ResumeStore durations are seconds; VideoItem wants milliseconds.
                    ResumeRow(entry, VideoItem(-1L, name, entry.duration.toLong() * 1000, uri, "", 0L))
                } else null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun foldersOf(videos: List<VideoItem>): List<FolderItem> {
        val map = LinkedHashMap<String, MutableList<VideoItem>>()
        for (v in videos)
            map.getOrPut(v.folder) { ArrayList() }.add(v)
        return map.map { (name, list) -> FolderItem(name, list.size, list.first()) }
    }

    private fun updateVideoSection() {
        when (viewMode) {
            ViewMode.ALL -> {
                binding.videosTitle.setText(R.string.home_your_videos)
                binding.foldersBtn.setText(R.string.home_folders)
                binding.videoGrid.adapter = videoAdapter
                videoAdapter.submit(allVideos.take(GRID_LIMIT))
                binding.videosEmpty.isVisible = allVideos.isEmpty()
                binding.videosMore.isVisible = allVideos.size > GRID_LIMIT
                if (allVideos.size > GRID_LIMIT)
                    binding.videosMore.text =
                        getString(R.string.home_videos_more, GRID_LIMIT, allVideos.size)
            }
            ViewMode.FOLDERS -> {
                binding.videosTitle.setText(R.string.home_folders)
                binding.foldersBtn.setText(R.string.home_all_videos)
                binding.videoGrid.adapter = folderAdapter
                folderAdapter.submit(foldersOf(allVideos))
                binding.videosEmpty.isVisible = allVideos.isEmpty()
                binding.videosMore.isVisible = false
            }
            ViewMode.FOLDER -> {
                binding.videosTitle.text = currentFolder
                binding.foldersBtn.setText(R.string.home_folders)
                binding.videoGrid.adapter = videoAdapter
                val inFolder = allVideos.filter { it.folder == currentFolder }
                videoAdapter.submit(inFolder)
                binding.videosEmpty.isVisible = inFolder.isEmpty()
                binding.videosMore.isVisible = false
            }
        }
    }

    // --- v1.1 home: thumbnails --------------------------------------------------

    /** MediaStore thumbnail, rounded to match the tile corners. Null when unavailable. */
    private fun loadThumbnailBitmap(video: VideoItem): Bitmap? {
        val cr = requireContext().contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cr.loadThumbnail(video.uri, Size(320, 180), null)
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Video.Thumbnails.getThumbnail(
                cr, video.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
        }
    }

    private fun loadThumb(video: VideoItem, target: ImageView) {
        val key = video.uri.toString()
        target.tag = key
        target.setImageDrawable(null) // placeholder background shows through
        thumbCache.get(key)?.let { target.setImageBitmap(it); return }
        thumbExecutor.execute {
            try {
                val bmp = loadThumbnailBitmap(video) ?: return@execute
                val rounded = roundBitmap(bmp, 12f * resources.displayMetrics.density)
                thumbCache.put(key, rounded)
                target.post { if (target.tag == key) target.setImageBitmap(rounded) }
            } catch (e: Exception) {
                // No thumbnail (SAF URI, corrupt file, thumb not generated yet) —
                // the placeholder tile stays. Never crashes the list.
            }
        }
    }

    private fun roundBitmap(src: Bitmap, radiusPx: Float): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(
            RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()),
            radiusPx, radiusPx, paint)
        return out
    }

    private fun formatDurationMs(ms: Long): String = formatDurationSec(ms / 1000)

    private fun formatDurationSec(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    // --- v1.1 home: adapters -----------------------------------------------------

    private inner class ContinueAdapter : RecyclerView.Adapter<ContinueAdapter.ViewHolder>() {
        private var items: List<ResumeRow> = emptyList()

        fun submit(list: List<ResumeRow>) {
            items = list
            notifyDataSetChanged()
        }

        inner class ViewHolder(val b: ItemContinueHomeBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemContinueHomeBinding.inflate(
                LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val row = items[position]
            holder.b.title.text = row.video.title
            holder.b.remaining.text = getString(
                R.string.home_time_left,
                formatDurationSec((row.entry.duration - row.entry.position).toLong()))
            holder.b.progress.progress =
                if (row.entry.duration > 0) row.entry.position * 1000 / row.entry.duration else 0
            loadThumb(row.video, holder.b.thumb)
            // NOTE: tapping resumes via the existing playFile(). Seeking to the saved
            // position is the player agent's job (MPVActivity must honour it); until
            // then playback starts from the beginning.
            holder.b.root.setOnClickListener { playFile(row.entry.path) }
            holder.b.root.setOnLongClickListener {
                ResumeStore.remove(requireContext(), row.entry.path)
                Toast.makeText(requireContext(), R.string.home_resume_removed, Toast.LENGTH_SHORT).show()
                refreshLibrary()
                true
            }
        }
    }

    private inner class VideoAdapter : RecyclerView.Adapter<VideoAdapter.ViewHolder>() {
        private var items: List<VideoItem> = emptyList()

        fun submit(list: List<VideoItem>) {
            items = list
            notifyDataSetChanged()
        }

        inner class ViewHolder(val b: ItemVideoHomeBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemVideoHomeBinding.inflate(
                LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val video = items[position]
            holder.b.title.text = video.title
            if (video.durationMs > 0) {
                holder.b.duration.isVisible = true
                holder.b.duration.text = formatDurationMs(video.durationMs)
            } else {
                holder.b.duration.isVisible = false
            }
            loadThumb(video, holder.b.thumb)
            holder.b.root.setOnClickListener { playFile(video.uri.toString()) }
        }
    }

    private inner class FolderAdapter : RecyclerView.Adapter<FolderAdapter.ViewHolder>() {
        private var items: List<FolderItem> = emptyList()

        fun submit(list: List<FolderItem>) {
            items = list
            notifyDataSetChanged()
        }

        inner class ViewHolder(val b: ItemFolderHomeBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val b = ItemFolderHomeBinding.inflate(
                LayoutInflater.from(parent.context), parent, false)
            return ViewHolder(b)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val folder = items[position]
            holder.b.folderName.text = folder.name
            holder.b.folderCount.text =
                resources.getQuantityString(R.plurals.home_folder_count, folder.count, folder.count)
            // Folder tiles keep the burgundy folder icon (no cover photo — the
            // 40dp icon is tinted, so a bitmap thumb would come out burgundy).
            holder.b.root.setOnClickListener {
                currentFolder = folder.name
                viewMode = ViewMode.FOLDER
                updateVideoSection()
            }
        }
    }

    companion object {
        private const val TAG = "mpv"

        /** Grid shows at most this many tiles (the grid lives inside a ScrollView,
            so it cannot recycle off-screen rows — the cap bounds that cost). */
        private const val GRID_LIMIT = 100

        // list of debug or testing activities that can be launched
        private val DEBUG_ACTIVITIES = arrayOf(
            "IntentTestActivity",
            "CodecInfoActivity"
        )
    }
}
