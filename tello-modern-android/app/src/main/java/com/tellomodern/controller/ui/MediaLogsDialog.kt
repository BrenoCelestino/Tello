package com.tellomodern.controller.ui

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import com.tellomodern.controller.databinding.DialogMediaLogsBinding
import com.tellomodern.controller.logging.TelloLogCollector
import com.tellomodern.controller.logging.TelloLogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MediaLogsDialog(
    context: Context,
    private val logManager: TelloLogManager,
    private val collector: TelloLogCollector,
    private val videosDir: File,
    private val photosDir: File,
    private val initialTab: Int = 1,
    private val statusNoteContextProvider: (() -> String)? = null
) : Dialog(context) {

    private lateinit var binding: DialogMediaLogsBinding
    private val adapter = LogAdapter()
    private var currentFilter: TelloLogManager.Category? = null
    private var searchQuery: String = ""
    private var uiScope: CoroutineScope? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogMediaLogsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        binding.btnCloseLogs.setOnClickListener { dismiss() }

        val tabTitles = listOf("Galeria MP4 & Fotos", "Logs Ao Vivo", "Coletor & Análise")
        val panels = listOf(binding.panelMediaGallery, binding.panelMediaLogs, binding.panelMediaCollector)
        tabTitles.forEach { t -> binding.tabLayoutMediaLogs.addTab(binding.tabLayoutMediaLogs.newTab().setText(t)) }
        binding.tabLayoutMediaLogs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                panels.forEachIndexed { idx, v -> v.visibility = if (idx == tab.position) View.VISIBLE else View.GONE }
                when (tab.position) {
                    0 -> refreshMediaList()
                    2 -> refreshCollectorPanel()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        binding.tabLayoutMediaLogs.getTabAt(initialTab.coerceIn(0, 2))?.select()

        setupGalleryPanel()
        setupLogsPanel()
        setupCollectorPanel()

        uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { scope ->
            scope.launch {
                logManager.version.collectLatest {
                    refreshLogsList()
                    if (binding.panelMediaCollector.visibility == View.VISIBLE) {
                        refreshCollectorSummaryOnly()
                    }
                }
            }
        }
    }

    private fun setupGalleryPanel() {
        binding.btnRefreshMedia.setOnClickListener { refreshMediaList() }
        refreshMediaList()
    }

    private fun refreshMediaList() {
        val vids = videosDir.listFiles { f -> f.isFile && f.name.endsWith(".mp4") }
            ?.sortedByDescending { it.lastModified() }.orEmpty()
        val pics = photosDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
            ?.sortedByDescending { it.lastModified() }.orEmpty()

        binding.txtMediaSummary.text = "${vids.size} vídeo(s) · ${pics.size} foto(s)"
        renderMediaGroup(binding.containerMediaVideos, vids, "video/mp4", "Nenhum vídeo gravado ainda.")
        renderMediaGroup(binding.containerMediaPhotos, pics, "image/jpeg", "Nenhuma foto capturada ainda.")
    }

    private fun renderMediaGroup(container: LinearLayout, files: List<File>, mime: String, emptyMsg: String) {
        container.removeAllViews()
        if (files.isEmpty()) {
            container.addView(TextView(context).apply {
                text = emptyMsg
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11.5f
                setPadding(4, 6, 4, 6)
            })
            return
        }
        val authority = "${context.packageName}.fileprovider"
        for (f in files) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#0E1626"))
                setPadding(10, 8, 10, 8)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 4 }
            }
            val info = TextView(context).apply {
                text = "${f.name}\n${fmtSize(f.length())}"
                setTextColor(Color.WHITE)
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnOpen = MaterialButton(context).apply {
                text = "Abrir"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener {
                    try {
                        val uri = FileProvider.getUriForFile(context, authority, f)
                        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        })
                    } catch (e: Exception) {
                        Toast.makeText(context, "Sem visualizador para $mime: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            val btnShare = MaterialButton(context).apply {
                text = "Enviar"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener {
                    val uri = FileProvider.getUriForFile(context, authority, f)
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }, "Compartilhar ${f.name}"))
                }
            }
            val btnDel = MaterialButton(context).apply {
                text = "Excluir"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener {
                    f.delete()
                    refreshMediaList()
                }
            }
            row.addView(info); row.addView(btnOpen); row.addView(btnShare); row.addView(btnDel)
            container.addView(row)
        }
    }

    private fun setupLogsPanel() {
        binding.recyclerLogs.layoutManager = LinearLayoutManager(context)
        binding.recyclerLogs.adapter = adapter

        binding.switchVerboseSticks.isChecked = logManager.logVerboseSticks
        binding.switchVerboseTelemetry.isChecked = logManager.logVerboseTelemetry
        binding.switchVerboseSticks.setOnCheckedChangeListener { _, chk -> logManager.logVerboseSticks = chk }
        binding.switchVerboseTelemetry.setOnCheckedChangeListener { _, chk -> logManager.logVerboseTelemetry = chk }

        binding.btnFilterAll.setOnClickListener { setFilter(null) }
        binding.btnFilterTx.setOnClickListener { setFilter(TelloLogManager.Category.TX) }
        binding.btnFilterRx.setOnClickListener { setFilter(TelloLogManager.Category.RX) }
        binding.btnFilterCmd.setOnClickListener { setFilter(TelloLogManager.Category.CMD) }
        binding.btnFilterTlm.setOnClickListener { setFilter(TelloLogManager.Category.TLM) }
        binding.btnFilterVid.setOnClickListener { setFilter(TelloLogManager.Category.VID) }
        binding.btnFilterBle.setOnClickListener { setFilter(TelloLogManager.Category.BLE) }
        binding.btnFilterNote.setOnClickListener { setFilter(TelloLogManager.Category.NOTE) }
        binding.btnFilterErr.setOnClickListener { setFilter(TelloLogManager.Category.ERR) }

        binding.editLogSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                searchQuery = s?.toString().orEmpty()
                refreshLogsList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnAddNote.setOnClickListener {
            val txt = binding.editOperatorNote.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) {
                val ctxInfo = statusNoteContextProvider?.invoke().orEmpty()
                logManager.log(
                    TelloLogManager.Level.INFO,
                    TelloLogManager.Category.NOTE,
                    "Anotação do Operador",
                    if (ctxInfo.isNotEmpty()) "$txt | $ctxInfo" else txt
                )
                binding.editOperatorNote.setText("")
                Toast.makeText(context, "Nota registrada no log e coletor!", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnClearLogs.setOnClickListener { logManager.clear() }
        binding.btnCopyLogs.setOnClickListener {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("TelloModernLogs", logManager.exportLogText()))
            Toast.makeText(context, "Log copiado!", Toast.LENGTH_SHORT).show()
        }
        binding.btnExportLogs.setOnClickListener { exportLogAndCsv() }
        refreshLogsList()
    }

    private fun setFilter(cat: TelloLogManager.Category?) {
        currentFilter = cat
        refreshLogsList()
    }

    private fun refreshLogsList() {
        val list = logManager.snapshot(currentFilter, searchQuery)
        adapter.submitList(list)
        val filterName = currentFilter?.name ?: "TODOS"
        binding.txtLogSummary.text = "${list.size} entradas ($filterName)"
        if (binding.switchAutoScroll.isChecked && list.isNotEmpty()) {
            binding.recyclerLogs.scrollToPosition(list.size - 1)
        }
    }

    private fun exportLogAndCsv() {
        try {
            val dir = File(context.cacheDir, "logs").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val logFile = File(dir, "tello_log_$stamp.log")
            val csvFile = File(dir, "tello_telemetry_$stamp.csv")
            logFile.writeText(logManager.exportLogText(), Charsets.UTF_8)
            csvFile.writeText(logManager.exportTelemetryCsv(), Charsets.UTF_8)

            val authority = "${context.packageName}.fileprovider"
            val uris = arrayListOf(
                FileProvider.getUriForFile(context, authority, logFile),
                FileProvider.getUriForFile(context, authority, csvFile)
            )
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "text/plain"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Exportar Logs & CSV"))
        } catch (e: Exception) {
            Toast.makeText(context, "Erro ao exportar: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupCollectorPanel() {
        binding.btnColNewSession.setOnClickListener {
            collector.startNewSession()
            refreshCollectorPanel()
            Toast.makeText(context, "Nova sessão de logs iniciada!", Toast.LENGTH_SHORT).show()
        }
        binding.btnColToggle.setOnClickListener {
            if (collector.statusSummary().active) collector.stopSession()
            else collector.startNewSession("Sessão Retomada")
            refreshCollectorPanel()
        }
        binding.btnColShareActiveZip.setOnClickListener {
            collector.statusSummary().sessionId?.let { shareSessionZip(it) }
        }
        binding.btnRefreshSessions.setOnClickListener { refreshCollectorPanel() }

        binding.chkColEnabled.setOnCheckedChangeListener { _, b -> collector.updateConfig(enabled = b); refreshCollectorSummaryOnly() }
        binding.chkColPackets.setOnCheckedChangeListener { _, b -> collector.updateConfig(capturePackets = b) }
        binding.chkColSticks50.setOnCheckedChangeListener { _, b -> collector.updateConfig(captureRawSticks50Hz = b) }
        binding.chkColVidRaw.setOnCheckedChangeListener { _, b -> collector.updateConfig(captureRawVideoDatagrams = b) }

        refreshCollectorPanel()
    }

    private fun refreshCollectorSummaryOnly() {
        val st = collector.statusSummary()
        binding.txtColActiveInfo.text = if (st.active) "Sessão ativa: ${st.sessionId} (${st.durationSec}s)" else "Coleta pausada"
        binding.txtColMetrics.text = "Eventos: ${st.appEvents} (Err:${st.errors} Warn:${st.warnings}) · TX/RX:${st.txPackets}/${st.rxPackets} · VidRX:${st.videoDatagramsRx} · BLE:${st.blePackets}"
        binding.btnColToggle.text = if (st.active) "PAUSAR COLETA" else "RETOMAR COLETA"
        binding.btnColShareActiveZip.visibility = if (st.sessionId != null) View.VISIBLE else View.GONE
    }

    private fun refreshCollectorPanel() {
        refreshCollectorSummaryOnly()
        val cfg = collector.getConfig()
        binding.chkColEnabled.isChecked = cfg.enabled
        binding.chkColPackets.isChecked = cfg.capturePackets
        binding.chkColSticks50.isChecked = cfg.captureRawSticks50Hz
        binding.chkColVidRaw.isChecked = cfg.captureRawVideoDatagrams

        val sessions = collector.listSessions()
        binding.containerSessions.removeAllViews()
        if (sessions.isEmpty()) {
            binding.containerSessions.addView(TextView(context).apply {
                text = "Nenhuma sessão salva ainda."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11.5f
            })
            return
        }
        for (s in sessions) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(Color.parseColor("#0E1626"))
                setPadding(10, 8, 10, 8)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 5 }
            }
            val txt = TextView(context).apply {
                val badge = if (s.active) "● ATIVA · " else ""
                text = "${s.sessionId}\n$badge${s.lastMode} · ${s.durationSec}s · TX:${s.txPackets}/RX:${s.rxPackets} · Vid:${s.videoDatagramsRx} · ${fmtSize(s.sizeBytes)}"
                setTextColor(Color.WHITE)
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnAn = MaterialButton(context).apply {
                text = "Analisar"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener { showSessionAnalysis(s.sessionId) }
            }
            val btnZip = MaterialButton(context).apply {
                text = ".ZIP"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener { shareSessionZip(s.sessionId) }
            }
            val btnDel = MaterialButton(context).apply {
                text = "Del"
                textSize = 10.5f
                insetTop = 0; insetBottom = 0
                setOnClickListener {
                    collector.deleteSession(s.sessionId)
                    binding.panelSessionAnalysis.visibility = View.GONE
                    refreshCollectorPanel()
                }
            }
            row.addView(txt); row.addView(btnAn); row.addView(btnZip); row.addView(btnDel)
            binding.containerSessions.addView(row)
        }
    }

    private fun showSessionAnalysis(sessionId: String) {
        val an = collector.analyzeSession(sessionId)
        binding.panelSessionAnalysis.visibility = View.VISIBLE
        binding.txtAnalysisHeader.text = "Análise: ${an.session.sessionId} (${an.session.lastMode} · ${an.session.durationSec}s · FW=${an.session.firmwareVersion})"
        binding.containerAnalysisDiags.removeAllViews()
        for (d in an.diagnostics) {
            val tv = TextView(context).apply {
                text = "[${d.severity}] ${d.title}\n${d.detail}"
                textSize = 11.5f
                setPadding(10, 6, 10, 6)
                setBackgroundColor(Color.parseColor("#090D16"))
                setTextColor(when (d.severity) {
                    "OK" -> Color.parseColor("#4ADE80")
                    "WARN" -> Color.parseColor("#FCD34D")
                    "ERROR" -> Color.parseColor("#FCA5A5")
                    else -> Color.parseColor("#67E8F9")
                })
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 4 }
            }
            binding.containerAnalysisDiags.addView(tv)
        }
        binding.txtAnalysisReportMd.text = an.reportMarkdown
    }

    private fun shareSessionZip(sessionId: String) {
        try {
            val outDir = File(context.cacheDir, "exports")
            val zipFile = collector.buildSessionZipFile(sessionId, outDir)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Exportar Pacote $sessionId.zip"))
        } catch (e: Exception) {
            Toast.makeText(context, "Erro ao gerar ZIP: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun fmtSize(b: Long): String = when {
        b >= 1048576L -> String.format(Locale.US, "%.2f MB", b / 1048576.0)
        b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    override fun onStop() {
        uiScope?.cancel()
        uiScope = null
        super.onStop()
    }
}
