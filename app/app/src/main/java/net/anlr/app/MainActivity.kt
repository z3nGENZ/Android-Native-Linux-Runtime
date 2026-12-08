package net.anlr.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors

/**
 * Dashboard (v0.2): runtime status card, the Debian rootfs download
 * catalog, and the installed-rootfs card (open terminal / delete).
 *
 * Downloads, installs and deletes all run on a single background
 * executor; the UI is only ever touched through [mainHandler].
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var busy = false
    @Volatile private var activeReleaseId: String? = null
    @Volatile private var installedInfoCache: RootfsInstaller.InstalledInfo? = null
    @Volatile private var infoLoading = false

    private lateinit var tvRuntimeVersion: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvRootfsStatus: TextView
    private lateinit var tvFreeSpace: TextView
    private lateinit var catalogContainer: LinearLayout
    private lateinit var tvNoRootfsHint: TextView
    private lateinit var installedCard: LinearLayout
    private lateinit var tvInstalledName: TextView
    private lateinit var tvInstalledSize: TextView
    private lateinit var btnOpenTerminal: Button
    private lateinit var btnDeleteRootfs: Button

    private class RowViews(val button: Button, val progress: ProgressBar)

    private val rowViews = HashMap<String, RowViews>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvRuntimeVersion = findViewById(R.id.tvRuntimeVersion)
        tvMode = findViewById(R.id.tvMode)
        tvRootfsStatus = findViewById(R.id.tvRootfsStatus)
        tvFreeSpace = findViewById(R.id.tvFreeSpace)
        catalogContainer = findViewById(R.id.catalogContainer)
        tvNoRootfsHint = findViewById(R.id.tvNoRootfsHint)
        installedCard = findViewById(R.id.installedCard)
        tvInstalledName = findViewById(R.id.tvInstalledName)
        tvInstalledSize = findViewById(R.id.tvInstalledSize)
        btnOpenTerminal = findViewById(R.id.btnOpenTerminal)
        btnDeleteRootfs = findViewById(R.id.btnDeleteRootfs)

        btnOpenTerminal.setOnClickListener {
            startActivity(Intent(this, TerminalActivity::class.java))
        }
        btnDeleteRootfs.setOnClickListener { confirmDelete() }

        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun refresh() {
        val runtime = RuntimeManager(this)
        tvRuntimeVersion.text = "v${NativeBridge.nativeVersion()}"
        tvMode.text = when (runtime.chooseMode()) {
            RuntimeManager.Mode.ROOTED -> "Rooted — direct chroot available"
            RuntimeManager.Mode.ROOTLESS -> "Rootless (PRoot) — no root needed"
        }
        val installed = RootfsInstaller.isInstalled(filesDir)
        tvRootfsStatus.text = when {
            installed -> installedInfoCache?.prettyName ?: "Installed"
            else -> "Not installed"
        }
        tvFreeSpace.text = formatBytes(StatFs(filesDir.absolutePath).availableBytes)

        installedCard.visibility = if (installed) View.VISIBLE else View.GONE
        tvNoRootfsHint.visibility = if (installed) View.GONE else View.VISIBLE
        if (installed) {
            tvInstalledName.text = installedInfoCache?.prettyName ?: "Debian"
            tvInstalledSize.text = installedInfoCache?.let {
                "Size on disk: ${formatBytes(it.sizeBytes)}"
            } ?: "Size on disk: …"
            btnOpenTerminal.isEnabled = !busy
            btnDeleteRootfs.isEnabled = !busy
            if (installedInfoCache == null && !infoLoading) loadInstalledInfo()
        }
        renderCatalog(installed)
    }

    private fun loadInstalledInfo() {
        infoLoading = true
        executor.execute {
            val info = RootfsInstaller.installedInfo(filesDir)
            mainHandler.post {
                infoLoading = false
                installedInfoCache = info
                refresh()
            }
        }
    }

    private fun renderCatalog(installed: Boolean) {
        catalogContainer.removeAllViews()
        rowViews.clear()
        val inflater = LayoutInflater.from(this)
        for (release in RootfsCatalog.RELEASES) {
            val row = inflater.inflate(R.layout.item_rootfs, catalogContainer, false)
            row.findViewById<TextView>(R.id.tvRelName).text = release.name
            row.findViewById<TextView>(R.id.tvRelDesc).text = release.desc
            row.findViewById<TextView>(R.id.tvRelSize).text = "Download size: ${release.sizeLabel}"
            val button = row.findViewById<Button>(R.id.btnRelAction)
            val progress = row.findViewById<ProgressBar>(R.id.pbRelProgress)
            when {
                installed -> {
                    button.text = "Installed"
                    button.isEnabled = false
                }
                busy && release.id == activeReleaseId -> {
                    button.text = "Working…"
                    button.isEnabled = false
                    progress.visibility = View.VISIBLE
                }
                busy -> {
                    button.text = "Download"
                    button.isEnabled = false
                }
                else -> {
                    button.text = "Download"
                    button.isEnabled = true
                    button.setOnClickListener { downloadAndInstall(release) }
                }
            }
            rowViews[release.id] = RowViews(button, progress)
            catalogContainer.addView(row)
        }
    }

    private fun downloadAndInstall(release: RootfsRelease) {
        if (busy) return
        busy = true
        activeReleaseId = release.id
        refresh()
        executor.execute {
            val tarFile = File(cacheDir, release.id + ".tar")
            try {
                RootfsInstaller.download(release, tarFile) { pct ->
                    onDownloadProgress(release.id, pct)
                }
                onInstallPhase(release.id)
                // Replace any previous (partial) rootfs.
                if (RootfsInstaller.rootfsDir(filesDir).exists()) {
                    RootfsInstaller.delete(filesDir)
                }
                RootfsInstaller.installTar(tarFile, RootfsInstaller.rootfsDir(filesDir))
                tarFile.delete()
                val info = RootfsInstaller.installedInfo(filesDir)
                mainHandler.post {
                    busy = false
                    activeReleaseId = null
                    installedInfoCache = info
                    if (!isFinishing && !isDestroyed) {
                        toast("Debian installed — open the terminal!")
                        refresh()
                    }
                }
            } catch (e: Exception) {
                tarFile.delete()
                mainHandler.post {
                    busy = false
                    activeReleaseId = null
                    if (!isFinishing && !isDestroyed) {
                        toast("Install failed: ${e.message ?: "unknown error"}")
                        refresh()
                    }
                }
            }
        }
    }

    private fun onDownloadProgress(releaseId: String, pct: Int) {
        mainHandler.post {
            val row = rowViews[releaseId] ?: return@post
            row.progress.visibility = View.VISIBLE
            row.progress.isIndeterminate = false
            row.progress.progress = pct
            row.button.text = "Downloading… $pct%"
        }
    }

    private fun onInstallPhase(releaseId: String) {
        mainHandler.post {
            val row = rowViews[releaseId] ?: return@post
            row.progress.visibility = View.VISIBLE
            row.progress.isIndeterminate = true
            row.button.text = "Installing…"
        }
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("Delete Debian?")
            .setMessage("The installed rootfs and everything inside it (packages, files, home directory) will be removed. You can download it again later.")
            .setPositiveButton("Delete") { _, _ -> deleteRootfs() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun deleteRootfs() {
        if (busy) return
        busy = true
        refresh()
        executor.execute {
            RootfsInstaller.delete(filesDir)
            mainHandler.post {
                busy = false
                installedInfoCache = null
                if (!isFinishing && !isDestroyed) {
                    toast("Debian removed")
                    refresh()
                }
            }
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
