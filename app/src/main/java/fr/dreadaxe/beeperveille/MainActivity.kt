package fr.dreadaxe.beeperveille

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import fr.dreadaxe.beeperveille.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private lateinit var repo: BeeperRepository
    private var allRooms: List<BeeperRoom> = emptyList()
    private var roomMap: Map<String, BeeperRoom> = emptyMap()
    private var loadedMessages: List<BeeperMessage> = emptyList()
    private var loadedWords: List<String> = emptyList()
    private var pendingExport = ""
    private var activeWatchId: String? = null
    private var pendingNotificationWatchId: String? = null
    private var pendingNotificationSince: Long? = null
    private var pendingNotificationUntil: Long? = null
    private var pendingAutoChatGpt: Boolean = false

    private val beeperPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) loadRooms() else b.statusText.text = "Autorisation Beeper refusée."
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val createTxt = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(pendingExport.toByteArray(Charsets.UTF_8)) }
    }
    private val createJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(pendingExport.toByteArray(Charsets.UTF_8)) }
    }

    private val drivePrefs by lazy { DriveWorker.prefs(this) }
    private val driveInput = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) bindDrive(uri, "input", "BeeperVeille-demande.json")
    }
    private val driveOutput = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) bindDrive(uri, "output", "BeeperVeille-reponse.json")
    }

    private fun bindDrive(uri: Uri, key: String, expected: String) {
        try {
            val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
            if (name != expected) return toast("Choisis le fichier $expected")
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                (if (key == "output") Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            contentResolver.takePersistableUriPermission(uri, flags)
            val old = drivePrefs.getString(key, null)
            val edit = drivePrefs.edit().putString(key, uri.toString())
            if (drivePrefs.contains("session")) {
                edit.putString("session", UUID.randomUUID().toString()).putString("state", "Fichier reconnecté · vérification en cours").apply()
                WorkManager.getInstance(this).enqueueUniqueWork(DriveWorker.ONCE, androidx.work.ExistingWorkPolicy.REPLACE,
                    androidx.work.OneTimeWorkRequestBuilder<DriveWorker>().build())
            } else edit.apply()
            if (old != null && old != uri.toString()) runCatching {
                contentResolver.releasePersistableUriPermission(Uri.parse(old), flags)
            }
            driveDialog()
        } catch (_: Exception) { toast("Impossible de conserver cet accès Drive") }
    }

    private fun chooseDriveRooms(history: Boolean = false, onSave: (Set<String>) -> Unit) {
        data class Row(val id: String, val service: String, val label: String, val group: Boolean)
        val allowed = drivePrefs.getStringSet("allowed", emptySet()).orEmpty()
        val rows = allRooms.filter { it.roomId.isNotBlank() && (!history || it.roomId in allowed) }.map { room ->
            val raw = protocolDisplayName(room)
            val service = when (raw.lowercase(Locale.ROOT)) {
                "facebookgo", "facebook", "messenger" -> "Messenger"
                "instagramgo", "instagram" -> "Instagram"
                "wechat" -> "WeChat"
                "google messages", "googlemessagesgo" -> "Google Messages"
                else -> raw
            }
            val server = Prefs.roomAlias(this, room.roomId).ifBlank { room.contextLabel }
            val title = listOf(server, room.title).filter { it.isNotBlank() }.joinToString(" › ")
            Row(room.roomId, service, "$title\n$service · ${shortRoomId(room.roomId)}", room.chatType.equals("group", true))
        }.sortedBy { it.label.lowercase(Locale.FRENCH) }
        if (rows.isEmpty()) return toast("Charge d’abord les salons Beeper.")
        val selected = drivePrefs.getStringSet(if (history) "historyRooms" else "allowed", emptySet()).orEmpty().toMutableSet()
        val services = rows.groupingBy { it.service }.eachCount().toSortedMap()
        val keys = services.keys.toList()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
        }
        val spinner = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Tous les services (${rows.size})") + keys.map { "$it (${services[it]})" })
        }
        val search = EditText(this).apply { hint = "Salon, serveur ou identifiant"; setSingleLine() }
        val groups = CheckBox(this).apply { text = "Groupes confirmés uniquement" }
        val count = android.widget.TextView(this)
        val bulk = LinearLayout(this)
        val add = Button(this).apply { text = "Tout cocher"; isAllCaps = false }
        val remove = Button(this).apply { text = "Décocher"; isAllCaps = false }
        bulk.addView(add, LinearLayout.LayoutParams(0, -2, 1f))
        bulk.addView(remove, LinearLayout.LayoutParams(0, -2, 1f))
        val list = android.widget.ListView(this).apply { choiceMode = android.widget.ListView.CHOICE_MODE_MULTIPLE }
        panel.addView(spinner)
        panel.addView(search)
        panel.addView(groups)
        panel.addView(bulk)
        panel.addView(count)
        panel.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        var visible = rows
        fun totals() {
            count.text = "${visible.count { it.id in selected }} / ${visible.size} cochés ici · ${selected.size} au total"
        }
        fun syncChecks() {
            list.clearChoices()
            visible.forEachIndexed { index, row -> if (row.id in selected) list.setItemChecked(index, true) }
            list.invalidateViews()
            totals()
        }
        fun filterRows() {
            val service = keys.getOrNull(spinner.selectedItemPosition - 1)
            val term = search.text.toString().trim()
            visible = rows.filter { (service == null || it.service == service) &&
                (!groups.isChecked || it.group) && (it.label.contains(term, true) || it.id.contains(term, true)) }
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, visible.map { it.label })
            syncChecks()
        }
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) = filterRows()
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        search.doAfterTextChanged { filterRows() }
        groups.setOnCheckedChangeListener { _, _ -> filterRows() }
        list.setOnItemClickListener { _, _, index, _ ->
            val id = visible[index].id
            if (list.isItemChecked(index)) selected.add(id) else selected.remove(id)
            totals()
        }
        add.setOnClickListener { visible.forEach { selected.add(it.id) }; syncChecks() }
        remove.setOnClickListener { visible.forEach { selected.remove(it.id) }; syncChecks() }
        filterRows()
        val dialog = AlertDialog.Builder(this).setTitle(if (history) "Historique complet" else "Accès Drive")
            .setView(panel).setNegativeButton("Annuler", null)
            .setNeutralButton("Vider", null).setPositiveButton("Valider", null).create()
        dialog.show()
        dialog.window?.setLayout(-1, -1)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { selected.clear(); syncChecks() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (!history && selected.isEmpty()) toast("Choisis un salon ou désactive Drive dans le menu précédent.")
            else {
                val picked = rows.filter { it.id in selected }
                val recap = picked.groupingBy { it.service }.eachCount().toSortedMap().entries.joinToString("\n") { "${it.key} · ${it.value}" }
                val missing = selected.size - picked.size
                val other = if (missing > 0) "\nDéjà autorisés hors liste · $missing" else ""
                AlertDialog.Builder(this).setTitle("Autoriser ${selected.size} conversations ?")
                    .setMessage(if (history) "$recap$other\n\nToute personne pouvant modifier la demande Drive pourra rechercher par mots-clés dans tout l’historique Beeper de ces conversations, avec jusqu’à 5 messages de contexte de chaque côté. Les autres restent limitées à 90 jours."
                        else "$recap$other\n\nLes conversations privées cochées sont incluses. Les personnes pouvant modifier la demande Drive pourront interroger jusqu’à 90 jours de messages. Les nouveaux salons resteront exclus.")
                    .setNegativeButton("Retour", null)
                    .setPositiveButton(if (history) "Enregistrer" else "Autoriser") { _, _ -> dialog.dismiss(); onSave(selected.toSet()) }.show()
            }
        }
    }

    private fun driveDialog() {
        val p = drivePrefs
        val wm = WorkManager.getInstance(this)
        val active = p.contains("session")
        val enabled = p.getStringSet("allowed", emptySet()).orEmpty()
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        fun option(title: String, action: () -> Unit) { items.add(title); actions.add(action) }
        fun checkNow() {
            p.edit().putString("state", "Vérification demandée · " + java.text.DateFormat.getTimeInstance().format(java.util.Date())).apply()
            wm.enqueueUniqueWork(DriveWorker.ONCE, androidx.work.ExistingWorkPolicy.REPLACE,
                androidx.work.OneTimeWorkRequestBuilder<DriveWorker>().build())
            toast("Vérification lancée. Rouvre le panneau pour voir le résultat.")
        }
        fun choose() {
            chooseDriveRooms { ids ->
                p.edit().putStringSet("allowed", ids).putStringSet("historyRooms", p.getStringSet("historyRooms", emptySet()).orEmpty().intersect(ids)).putString("session", UUID.randomUUID().toString())
                    .putString("state", "Sélection enregistrée").apply()
                wm.enqueueUniquePeriodicWork(DriveWorker.PERIODIC, ExistingPeriodicWorkPolicy.REPLACE,
                    PeriodicWorkRequestBuilder<DriveWorker>(15, TimeUnit.MINUTES).build())
                checkNow()
            }
        }
        if (active) {
            option("Modifier les salons autorisés") { choose() }
            option("Historique complet · ${p.getStringSet("historyRooms", emptySet()).orEmpty().size}") {
                chooseDriveRooms(history = true) { ids ->
                    p.edit().putStringSet("historyRooms", ids.intersect(enabled))
                        .putString("session", UUID.randomUUID().toString()).remove("last").apply()
                    checkNow()
                }
            }
            option("Vérifier maintenant") { checkNow() }
            option("Coller une demande de secours") {
                val field = EditText(this).apply { hint = "Demande JSON de recherche"; maxLines = 5 }
                AlertDialog.Builder(this).setTitle("Recherche manuelle").setView(field)
                    .setNegativeButton("Annuler", null).setPositiveButton("Vérifier") { _, _ ->
                        val q = runCatching { org.json.JSONObject(field.text.toString()) }.getOrNull()
                        val room = allRooms.firstOrNull { it.roomId == q?.optString("roomId") && it.roomId in enabled }
                        val days = q?.optInt("days", 0) ?: 0
                        val history = q?.optString("action") == "history"
                        if (room == null || q == null || (!history && (days !in 1..90 || q.optString("action") != "search")) ||
                            !q.optString("id").matches(Regex("[A-Za-z0-9_-]{1,80}")) || q.toString().toByteArray().size > 3000) {
                            toast("Demande invalide ou salon non autorisé.")
                        } else {
                            AlertDialog.Builder(this).setTitle("Confirmer l’export Drive")
                                .setMessage("${room.title} · ${room.protocol}\n${room.roomId}\n${if (history) "Historique complet · contexte ±${q.optInt("context", 2)}" else "$days jours"} · filtre « ${q.optString("term")} »\nLa réponse Drive sera remplacée.")
                                .setNegativeButton("Annuler", null).setPositiveButton("Exporter") { _, _ ->
                                    val data = Data.Builder().putString("manual", q.toString()).putString("session", p.getString("session", null)).build()
                                    wm.enqueueUniqueWork(DriveWorker.ONCE, androidx.work.ExistingWorkPolicy.REPLACE,
                                        androidx.work.OneTimeWorkRequestBuilder<DriveWorker>().setInputData(data).build())
                                    toast("Export lancé")
                                }.show()
                        }
                    }.show()
            }
            option("Reconnecter la demande (.json)") { driveInput.launch(arrayOf("*/*")) }
            option("Reconnecter la réponse (.json)") { driveOutput.launch(arrayOf("*/*")) }
            option("Désactiver et dissocier les fichiers") {
                val files = listOf("input", "output").mapNotNull { p.getString(it, null) }
                p.edit().clear().apply()
                wm.cancelUniqueWork(DriveWorker.PERIODIC)
                wm.cancelUniqueWork(DriveWorker.ONCE)
                contentResolver.persistedUriPermissions.filter { it.uri.toString() in files }.forEach {
                    runCatching { contentResolver.releasePersistableUriPermission(it.uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (it.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)) }
                }
                toast("Désactivé. La dernière réponse reste dans Drive.")
            }
        } else {
            if (!p.contains("input")) option("1 · Choisir BeeperVeille-demande.json") { driveInput.launch(arrayOf("*/*")) }
            else if (!p.contains("output")) option("2 · Choisir BeeperVeille-reponse.json") { driveOutput.launch(arrayOf("*/*")) }
            else option("3 · Autoriser les salons") { choose() }
            if (p.contains("input")) option("Recommencer la configuration") { p.edit().clear().apply(); driveDialog() }
        }
        AlertDialog.Builder(this)
            .setTitle(if (active) "Drive · ${enabled.size} salon(s)" else "Drive · désactivé")
            .setItems(items.toTypedArray()) { _, i -> actions[i]() }
            .setView(android.widget.TextView(this).apply {
                setPadding(48, 24, 48, 32)
                text = if (active) p.getString("state", "En attente") + "\n" +
                    (if (p.getString("state", "").orEmpty().startsWith("Réponse ")) "" else p.getString("lastWrite", "").orEmpty())
                else "Utilise uniquement les deux fichiers privés dédiés. Toute personne pouvant modifier la demande peut interroger les salons autorisés. La réponse est écrasée à chaque demande. Drive peut garder les anciennes versions. Vérification toutes les 15 min environ."
            }).setNegativeButton("Fermer", null).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.driveButton.setOnClickListener { driveDialog() }
        repo = BeeperRepository(contentResolver)
        captureNotificationIntent(intent)

        b.periodSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            PERIOD_LABELS
        )
        b.watchIntervalSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            WATCH_INTERVAL_LABELS
        )
        val savedHours = Prefs.intervalHours(this)
        b.watchIntervalSpinner.setSelection(
            WATCH_INTERVAL_HOURS.indexOf(savedHours).takeIf { it >= 0 } ?: 1
        )
        b.sourceDiscord.isChecked = true
        b.groupOnlyCheck.isChecked = true
        b.watchSwitch.isChecked = false
        b.keywordFilterCheck.isChecked = false
        updateAdvancedVisibility()

        WorkManager.getInstance(this).cancelUniqueWork(WORK_NAME)
        renderSavedWatches()

        b.searchRooms.doAfterTextChanged { renderRooms(it?.toString().orEmpty()) }
        b.reloadRoomsButton.setOnClickListener { loadRooms() }
        b.newWatchButton.setOnClickListener { newWatch() }
        b.cancelEditButton.setOnClickListener { closeEditor() }
        b.saveWatchButton.setOnClickListener { saveCurrentWatch() }
        b.loadButton.setOnClickListener { loadWatch(activeWatchId) }
        b.copyButton.setOnClickListener { copyExport() }
        b.shareButton.setOnClickListener { shareExport() }
        b.exportButton.setOnClickListener { exportTxt() }
        b.exportJsonButton.setOnClickListener { exportJson() }
        b.shareChatgptButton.setOnClickListener { shareToChatGpt() }
        b.roomsHeaderButton.setOnClickListener { toggleRoomsPicker() }
        b.keywordFilterCheck.setOnCheckedChangeListener { _, _ -> updateAdvancedVisibility() }
        b.watchSwitch.setOnCheckedChangeListener { _, _ -> updateAdvancedVisibility() }
        b.groupOnlyCheck.setOnCheckedChangeListener { _, _ -> renderRooms(b.searchRooms.text?.toString().orEmpty()) }

        listOf(
            b.sourceDiscord, b.sourceWhatsapp, b.sourceTelegram, b.sourceSignal,
            b.sourceSlack, b.sourceGmessages, b.sourceBeeper, b.sourceOther
        ).forEach { cb ->
            cb.setOnCheckedChangeListener { _, _ -> renderRooms(b.searchRooms.text?.toString().orEmpty()) }
        }

        requestBeeperAccess()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureNotificationIntent(intent)
        if (allRooms.isNotEmpty()) handlePendingNotificationLaunch()
        else requestBeeperAccess()
    }

    private fun captureNotificationIntent(intent: Intent?) {
        if (intent == null || !intent.hasExtra(EXTRA_NOTIFICATION_SINCE)) return
        pendingNotificationWatchId = intent.getStringExtra(EXTRA_WATCH_ID)
        pendingNotificationSince = intent.getLongExtra(EXTRA_NOTIFICATION_SINCE, 0L).takeIf { it > 0 }
        pendingNotificationUntil = intent.getLongExtra(EXTRA_NOTIFICATION_UNTIL, 0L).takeIf { it > 0 }
        pendingAutoChatGpt = intent.getBooleanExtra(EXTRA_AUTO_CHATGPT, false)
    }

    private fun handlePendingNotificationLaunch() {
        val since = pendingNotificationSince ?: return
        val until = pendingNotificationUntil ?: System.currentTimeMillis()
        val watchId = pendingNotificationWatchId
        val autoChat = pendingAutoChatGpt

        pendingNotificationWatchId = null
        pendingNotificationSince = null
        pendingNotificationUntil = null
        pendingAutoChatGpt = false

        watchId?.let { Prefs.getWatch(this, it) }?.let { applyWatchConfig(it, showEditor = false) }
        loadWatch(watchId, since, until, autoChat)
    }

    private fun requestBeeperAccess() {
        val permission = "com.beeper.android.permission.READ_PERMISSION"
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) loadRooms()
        else beeperPermission.launch(permission)
    }

    private fun diagnoseBeeper(): String {
        val permission = "com.beeper.android.permission.READ_PERMISSION"
        val readGranted = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

        val beeperVersion = try {
            val info = packageManager.getPackageInfo("com.beeper.android", 0)
            info.versionName ?: "version inconnue"
        } catch (_: PackageManager.NameNotFoundException) {
            "non visible / non installé"
        }

        val provider = packageManager.resolveContentProvider("com.beeper.api", PackageManager.MATCH_ALL)
        val providerText = if (provider == null) {
            "absent"
        } else {
            "${provider.packageName} / exported=${provider.exported}"
        }

        val rawQuery = try {
            val uri = Uri.parse("content://com.beeper.api/chats?limit=1")
            val count = contentResolver.query(uri, null, null, null, null)?.use { it.count } ?: -1
            "OK ($count ligne)"
        } catch (e: SecurityException) {
            "REFUSÉE: ${e.message ?: "permission"}"
        } catch (e: Throwable) {
            "ERREUR: ${e.javaClass.simpleName}: ${e.message ?: "sans détail"}"
        }

        return "Diagnostic — Beeper $beeperVersion • READ=${if (readGranted) "accordée" else "REFUSÉE"} • Provider=$providerText • Requête brute=$rawQuery"
    }

    private fun loadRooms() {
        b.statusText.text = "Récupération des conversations Beeper…"
        lifecycleScope.launch {
            try {
                allRooms = repo.listRooms().map { Prefs.network(this@MainActivity, it) }
                roomMap = allRooms.associateBy { it.roomId }
                renderRooms(b.searchRooms.text?.toString().orEmpty())
                val sources = repo.lastProtocols
                    .map { protocolDisplayName(it) }
                    .distinct()
                    .sorted()
                    .joinToString(", ")
                b.statusText.text = if (allRooms.isNotEmpty()) {
                    "${allRooms.size} conversation(s) disponible(s)" +
                        if (sources.isNotBlank()) " • $sources" else ""
                } else {
                    "Aucune conversation Beeper accessible. ${diagnoseBeeper()}"
                }
                handlePendingNotificationLaunch()
            } catch (e: Throwable) {
                b.statusText.text = "Impossible de lire Beeper : ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun renderRooms(query: String) {
        val selected = Prefs.selectedRooms(this)
        b.roomsContainer.removeAllViews()
        val q = query.trim()
        val wantedProtocols = currentProtocols()

        val candidates = allRooms.filter { room ->
            protocolSelected(room, wantedProtocols) &&
                (!b.groupOnlyCheck.isChecked || room.chatType.isBlank() || room.chatType.equals("group", true))
        }

        val duplicateTitles = candidates
            .groupingBy { it.title.removePrefix("#").lowercase(Locale.FRENCH) }
            .eachCount()

        val matching = candidates.filter { room ->
            if (q.isBlank()) true
            else listOf(
                room.title,
                room.contextLabel,
                Prefs.roomAlias(this, room.roomId),
                room.messagePreview,
                protocolDisplayName(room),
                shortRoomId(room.roomId)
            ).any { it.contains(q, true) }
        }

        val ordered = if (q.isBlank()) {
            matching.sortedWith(
                compareByDescending<BeeperRoom> { selected.contains(it.roomId) }
                    .thenByDescending { it.timestamp }
            )
        } else matching

        val displayLimit = if (q.isBlank()) 60 else 200
        val filtered = ordered.take(displayLimit)

        filtered.forEach { room ->
            val isDiscord = normalizedProtocol(room) == "discord"
            val server = if (isDiscord) roomServerLabel(room) else ""
            val channel = room.title.removePrefix("#")
            val isDuplicate = (duplicateTitles[channel.lowercase(Locale.FRENCH)] ?: 0) > 1

            val primaryName = when {
                isDiscord && server.isNotBlank() -> "$server › #$channel"
                isDiscord -> "#$channel"
                else -> room.title
            }
            val primary = "${protocolDisplayName(room)} • $primaryName"

            val preview = room.messagePreview
                .replace(Regex("\\s+"), " ")
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let { if (it.length <= 62) it else it.take(61) + "…" }

            val secondary = buildList {
                if (room.unreadCount > 0) add("${room.unreadCount} non lu(s)")
                if (isDiscord && isDuplicate && server.isBlank()) add("⚠ serveur à préciser")
                preview?.let { add(it) }
            }.joinToString(" • ")

            val styled = SpannableStringBuilder().apply {
                val p0 = length
                append(primary)
                setSpan(StyleSpan(Typeface.BOLD), p0, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                if (secondary.isNotBlank()) append("\n").append(secondary)
            }

            val cb = CheckBox(this).apply {
                text = styled
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                tag = room.roomId
                isChecked = selected.contains(room.roomId)
                setOnCheckedChangeListener { _, _ ->
                    saveRoomSelection()
                    updateRoomsHeader()
                }
                setOnLongClickListener {
                    editRoomReference(room)
                    true
                }
            }
            b.roomsContainer.addView(cb)
        }

        if (filtered.isEmpty()) {
            val info = android.widget.TextView(this).apply {
                text = if (allRooms.isEmpty()) {
                    "Aucune conversation chargée."
                } else {
                    "Aucune conversation ne correspond aux sources et filtres choisis."
                }
                setPadding(12, 12, 12, 12)
            }
            b.roomsContainer.addView(info)
        } else if (ordered.size > filtered.size) {
            val info = android.widget.TextView(this).apply {
                text = "Affichage de ${filtered.size} sur ${ordered.size}. Utilise la recherche pour affiner."
                setPadding(12, 10, 12, 14)
            }
            b.roomsContainer.addView(info)
        }
        updateRoomsHeader()
    }

    private fun currentProtocols(): Set<String> = buildSet {
        if (b.sourceDiscord.isChecked) add("discord")
        if (b.sourceWhatsapp.isChecked) add("whatsapp")
        if (b.sourceTelegram.isChecked) add("telegram")
        if (b.sourceSignal.isChecked) add("signal")
        if (b.sourceSlack.isChecked) add("slack")
        if (b.sourceGmessages.isChecked) add("gmessages")
        if (b.sourceBeeper.isChecked) add("beeper")
        if (b.sourceOther.isChecked) add("other")
    }.ifEmpty { setOf("discord") }

    private fun protocolSelected(room: BeeperRoom, selected: Set<String>): Boolean {
        val key = normalizedProtocol(room)
        return key in selected || (key == "other" && "other" in selected)
    }

    private fun normalizedProtocol(room: BeeperRoom): String {
        val p = room.protocol.lowercase(Locale.ROOT).trim()
        val id = room.roomId.lowercase(Locale.ROOT)

        return when {
            p == "discord" || p.contains("discord") || id.contains("discord") -> "discord"
            p == "whatsapp" || p.contains("whatsapp") || id.contains("whatsapp") -> "whatsapp"
            p == "telegram" || p.contains("telegram") || id.contains("telegram") -> "telegram"
            p == "signal" || p.contains("signal") || id.contains("signal") -> "signal"
            p == "slack" || p.contains("slack") || id.contains("slack") -> "slack"

            p in setOf("gmessages", "googlemessages", "google-messages", "google_messages", "rcs", "sms", "android-sms", "android_sms") ||
                p.contains("gmessages") ||
                p.contains("googlemessages") ||
                p.contains("google-messages") ||
                id.contains("gmessages") ||
                id.contains("googlemessages") ||
                id.contains("google-messages") -> "gmessages"

            p == "beeper" || p == "matrix" || p.contains("matrix") -> "beeper"
            else -> "other"
        }
    }

    private fun protocolDisplayName(room: BeeperRoom): String = when (normalizedProtocol(room)) {
        "discord" -> "Discord"
        "whatsapp" -> "WhatsApp"
        "telegram" -> "Telegram"
        "signal" -> "Signal"
        "slack" -> "Slack"
        "gmessages" -> "Google Messages"
        "beeper" -> "Beeper"
        else -> room.protocol.ifBlank { "Autre" }
    }

    private fun protocolDisplayName(protocolRaw: String): String = when {
        protocolRaw.equals("discord", true) || protocolRaw.contains("discord", true) -> "Discord"
        protocolRaw.equals("whatsapp", true) || protocolRaw.contains("whatsapp", true) -> "WhatsApp"
        protocolRaw.equals("telegram", true) || protocolRaw.contains("telegram", true) -> "Telegram"
        protocolRaw.equals("signal", true) || protocolRaw.contains("signal", true) -> "Signal"
        protocolRaw.equals("slack", true) || protocolRaw.contains("slack", true) -> "Slack"
        protocolRaw.lowercase(Locale.ROOT) in setOf("gmessages", "googlemessages", "google-messages", "google_messages", "rcs", "sms", "android-sms", "android_sms") ||
            protocolRaw.contains("gmessages", true) ||
            protocolRaw.contains("googlemessages", true) -> "Google Messages"
        protocolRaw.equals("beeper", true) || protocolRaw.equals("matrix", true) || protocolRaw.contains("matrix", true) -> "Beeper"
        else -> protocolRaw.ifBlank { "Autre" }
    }

    private fun updateRoomsHeader() {
        val count = Prefs.selectedRooms(this).size
        val suffix = if (b.roomsPickerContainer.visibility == View.VISIBLE) "▾" else "▸"
        b.roomsHeaderButton.text = "Conversations ($count sélectionnée${if (count > 1) "s" else ""}) $suffix"
    }

    private fun toggleRoomsPicker() {
        b.roomsPickerContainer.visibility =
            if (b.roomsPickerContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        updateRoomsHeader()
    }

    private fun updateAdvancedVisibility() {
        b.keywordOptionsContainer.visibility = if (b.keywordFilterCheck.isChecked) View.VISIBLE else View.GONE
        b.automationOptionsContainer.visibility = if (b.watchSwitch.isChecked) View.VISIBLE else View.GONE
    }

    private fun closeEditor() {
        b.configPanel.visibility = View.GONE
        activeWatchId = null
    }

    private fun roomServerLabel(room: BeeperRoom): String {
        return Prefs.roomAlias(this, room.roomId).ifBlank { room.contextLabel }
    }

    private fun shortRoomId(roomId: String): String {
        val core = roomId.substringBefore(':').removePrefix("!")
        return if (core.length <= 8) core else core.takeLast(8)
    }

    private fun effectiveRoomMap(): Map<String, BeeperRoom> {
        return roomMap.mapValues { (_, room) ->
            val isDiscord = normalizedProtocol(room) == "discord"
            val server = if (isDiscord) roomServerLabel(room) else ""
            val channel = room.title.removePrefix("#")
            val conversation = when {
                isDiscord && server.isNotBlank() -> "$server › #$channel"
                isDiscord -> "#$channel [${shortRoomId(room.roomId)}]"
                else -> room.title
            }
            room.copy(title = "${protocolDisplayName(room)} • $conversation")
        }
    }

    private fun editRoomReference(room: BeeperRoom) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, 0, p, 0)
        }
        val isDiscord = normalizedProtocol(room) == "discord"
        val alias = EditText(this).apply {
            hint = if (isDiscord) "Nom du serveur Discord" else "Repère / contexte de la conversation (facultatif)"
            setText(Prefs.roomAlias(this@MainActivity, room.roomId).ifBlank { room.contextLabel })
        }
        val url = EditText(this).apply {
            hint = "URL source de la conversation (facultatif)"
            setText(Prefs.roomUrl(this@MainActivity, room.roomId))
        }
        val networks = listOf(null, "discord", "gmessages", "whatsapp", "telegram", "signal", "slack")
        val picker = android.widget.Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Réseau automatique", "Discord", "Google Messages", "WhatsApp", "Telegram", "Signal", "Slack"))
            setSelection(networks.indexOf(Prefs.network(this@MainActivity, room.copy(protocol = "")).protocol).coerceAtLeast(0))
        }
        box.addView(picker)
        box.addView(alias)
        box.addView(url)

        AlertDialog.Builder(this)
            .setTitle("Références — ${room.title}")
            .setMessage("Tu peux enregistrer un repère et l’URL source de cette conversation. Pour Discord, Telegram ou Slack, Beeper Veille tentera ensuite de reconstruire les permaliens de messages quand les identifiants le permettent. Pour les autres réseaux, l’URL de conversation sera conservée sans inventer de lien de message.")
            .setView(box)
            .setPositiveButton("Enregistrer") { _, _ ->
                Prefs.overrideNetwork(this, room.roomId, networks[picker.selectedItemPosition])
                Prefs.setRoomAlias(this, room.roomId, alias.text?.toString().orEmpty())
                Prefs.setRoomUrl(this, room.roomId, url.text?.toString().orEmpty())
                loadRooms()
            }
            .setNeutralButton("Effacer") { _, _ ->
                Prefs.overrideNetwork(this, room.roomId, null)
                Prefs.setRoomAlias(this, room.roomId, "")
                Prefs.setRoomUrl(this, room.roomId, "")
                loadRooms()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun currentSelectedRooms(): Set<String> {
        val out = mutableSetOf<String>()
        for (i in 0 until b.roomsContainer.childCount) {
            val v = b.roomsContainer.getChildAt(i)
            if (v is CheckBox && v.isChecked && v.tag is String) out += v.tag as String
        }
        return out
    }

    private fun saveRoomSelection() {
        val visible = currentSelectedRooms()
        val visibleIds = (0 until b.roomsContainer.childCount).mapNotNull { i -> b.roomsContainer.getChildAt(i).tag as? String }.toSet()
        val keptHidden = Prefs.selectedRooms(this) - visibleIds
        Prefs.setSelectedRooms(this, keptHidden + visible)
    }

    private fun loadWatch(
        watchId: String? = null,
        overrideSince: Long? = null,
        overrideUntil: Long? = null,
        autoShareToChatGpt: Boolean = false
    ) {
        saveRoomSelection()
        val selected = Prefs.selectedRooms(this)
        if (selected.isEmpty()) { toast("Choisis au moins un salon."); return }
        val keywordText = if (b.keywordFilterCheck.isChecked) b.keywordsInput.text?.toString().orEmpty() else ""
        loadedWords = DigestBuilder.keywords(keywordText)
        Prefs.setKeywords(this, keywordText)
        b.statusText.text = "Récupération des messages…"
        b.loadButton.isEnabled = false
        lifecycleScope.launch {
            try {
                val now = System.currentTimeMillis()
                val all = mutableListOf<BeeperMessage>()
                val notificationWindow = overrideSince != null
                val fullHistory = !notificationWindow && currentPeriodCode() == PERIOD_ALL

                selected.forEach { roomId ->
                    val roomName = effectiveRoomMap()[roomId]?.title ?: roomMap[roomId]?.title ?: roomId
                    val msgs = when {
                        notificationWindow -> repo.messagesSince(
                            roomId,
                            overrideSince ?: 0L,
                            overrideUntil ?: now
                        )
                        fullHistory -> repo.allMessages(roomId) { fetched, total ->
                            runOnUiThread {
                                b.statusText.text = "Historique complet — $roomName : $fetched / $total message(s)…"
                            }
                        }
                        else -> {
                            val (since, until) = periodBounds(roomId, now, watchId)
                            repo.messagesSince(roomId, since, until)
                        }
                    }

                    val filtered = if (loadedWords.isNotEmpty()) {
                        DigestBuilder.selectKeywordContext(msgs, loadedWords, if (b.contextCheck.isChecked) 2 else 0)
                    } else msgs

                    all += filtered
                    val newest = msgs.maxOfOrNull { it.timestamp }
                    if (newest != null) {
                        if (watchId != null) Prefs.setLastWatchRun(this@MainActivity, watchId, roomId, newest)
                        else Prefs.setLastManual(this@MainActivity, roomId, newest)
                    }
                }

                loadedMessages = all.distinctBy { it.roomId to it.originalId }.sortedBy { it.timestamp }
                b.digestText.text = DigestBuilder.localDigest(effectiveRoomMap(), loadedMessages, loadedWords, messageReferences())

                val oldest = loadedMessages.minOfOrNull { it.timestamp }
                val oldestText = oldest?.let {
                    SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.FRENCH).format(Date(it))
                }
                b.statusText.text = buildString {
                    append("${loadedMessages.size} message(s) retenu(s).")
                    if (oldestText != null) append(" Plus ancien : $oldestText.")
                    if (fullHistory) append(" Historique Beeper parcouru jusqu'au bout.")
                    if (notificationWindow) append(" Résultat de la notification.")
                }

                val hasMessages = loadedMessages.isNotEmpty()
                b.resultPanel.visibility = View.VISIBLE
                b.resultTitle.text = "Résultat — ${currentWatchLabel()}"
                b.copyButton.isEnabled = hasMessages
                b.shareButton.isEnabled = hasMessages
                b.exportButton.isEnabled = hasMessages
                b.exportJsonButton.isEnabled = hasMessages
                b.shareChatgptButton.isEnabled = hasMessages

                if (hasMessages && autoShareToChatGpt) {
                    shareToChatGpt()
                } else if (hasMessages && notificationWindow) {
                    b.root.post {
                        b.root.smoothScrollTo(0, (b.shareChatgptButton.top - 120).coerceAtLeast(0))
                    }
                }
            } catch (e: Throwable) {
                b.statusText.text = "Erreur : ${e.message ?: e.javaClass.simpleName}"
            } finally {
                b.loadButton.isEnabled = true
            }
        }
    }

    private fun periodBounds(roomId: String, now: Long, watchId: String? = null): Pair<Long, Long> {
        val zone = ZoneId.systemDefault()
        fun start(day: LocalDate) = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (currentPeriodCode()) {
            PERIOD_SINCE_LAST -> ((watchId?.let { Prefs.lastWatchRun(this, it, roomId) } ?: Prefs.lastManual(this, roomId)).takeIf { it > 0 } ?: start(today)) to now
            PERIOD_TODAY -> start(today) to now
            PERIOD_YESTERDAY -> start(today.minusDays(1)) to (start(today) - 1)
            PERIOD_2_DAYS -> start(today.minusDays(1)) to now
            PERIOD_3_DAYS -> start(today.minusDays(2)) to now
            PERIOD_7_DAYS -> start(today.minusDays(6)) to now
            PERIOD_30_DAYS -> start(today.minusDays(29)) to now
            else -> start(today) to now
        }
    }

    private fun currentPeriodCode(): Int =
        PERIOD_CODES.getOrElse(b.periodSpinner.selectedItemPosition) { PERIOD_SINCE_LAST }

    private fun messageReferences(): Map<String, MessageReference> {
        val out = mutableMapOf<String, MessageReference>()
        loadedMessages.forEach { message ->
            val room = roomMap[message.roomId] ?: effectiveRoomMap()[message.roomId] ?: return@forEach
            out[SourceLinkResolver.key(message.roomId, message.originalId)] = SourceLinkResolver.build(
                room = room,
                message = message,
                configuredConversationUrl = Prefs.roomUrl(this, message.roomId)
            )
        }
        return out
    }

    private fun currentRawExport(): String =
        DigestBuilder.rawTxt(effectiveRoomMap(), loadedMessages, loadedWords, messageReferences())

    private fun currentJsonExport(): String =
        DigestBuilder.rawJson(
            effectiveRoomMap(),
            loadedMessages,
            loadedWords,
            messageReferences(),
            currentChatTitle()
        )

    private fun copyExport() {
        val text = currentRawExport()
        if (text.length > 500_000) {
            toast("Texte trop long pour un collage fiable. Utilise Partager : l'app enverra un fichier TXT.")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Beeper Veille", text))
        toast("Veille copiée dans le presse-papiers.")
    }

    private fun shareExport() {
        val text = currentRawExport()
        if (text.length <= 180_000) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, "Partager la veille"))
            return
        }

        val dir = File(cacheDir, "shared").apply { mkdirs() }
        val file = File(dir, "Beeper_Veille_${LocalDate.now()}.txt")
        file.writeText(text, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(this, "${packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Partager la veille (fichier TXT)"))
    }

    private fun exportTxt() {
        pendingExport = currentRawExport()
        val date = LocalDate.now().toString()
        createTxt.launch("Beeper_Veille_$date.txt")
    }

    private fun exportJson() {
        pendingExport = currentJsonExport()
        val date = LocalDate.now().toString()
        createJson.launch("Beeper_Veille_$date.json")
    }

    private fun currentWatchLabel(): String {
        activeWatchId?.let { id ->
            Prefs.getWatch(this, id)?.name?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        b.watchNameInput.text?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val roomNames = loadedMessages.mapNotNull { effectiveRoomMap()[it.roomId]?.title }.distinct()
        if (roomNames.size == 1) return roomNames.first()
        return "Veille Beeper"
    }

    private fun currentPeriodLabel(): String =
        PERIOD_LABELS.getOrElse(b.periodSpinner.selectedItemPosition) { "Période personnalisée" }

    private fun currentSourceLabel(): String {
        val labels = currentProtocols().filterNot { it == "other" }.map { protocolDisplayName(it) }.distinct()
        return when {
            "other" in currentProtocols() && labels.isEmpty() -> "Autres"
            "other" in currentProtocols() -> (labels + "Autres").joinToString("+")
            labels.size <= 2 -> labels.joinToString("+")
            else -> "Multi-sources"
        }.ifBlank { "Beeper" }
    }

    private fun currentChatTitle(): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.FRENCH).format(Date())
        val filter = if (loadedWords.isNotEmpty()) {
            " — filtre " + loadedWords.take(3).joinToString("+")
        } else ""
        return "VEILLE — $date — ${currentWatchLabel()} — ${currentSourceLabel()} — ${currentPeriodLabel()}$filter"
            .take(140)
    }

    private fun shareToChatGpt() {
        val chatTitle = currentChatTitle()
        var text = DigestBuilder.chatGptPrompt(
            effectiveRoomMap(),
            loadedMessages,
            loadedWords,
            messageReferences(),
            chatTitle
        )
        if (text.length > 180_000) text = text.take(180_000) + "\n\n[Export tronqué par l'application : réduire la période ou les salons pour tout transmettre.]"
        val direct = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, chatTitle)
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage("com.openai.chatgpt")
        }
        try { startActivity(direct) } catch (_: ActivityNotFoundException) {
            direct.setPackage(null)
            startActivity(Intent.createChooser(direct, "Partager — $chatTitle"))
        }
    }

    private fun newWatch() {
        activeWatchId = null
        b.editorTitle.text = "Nouvelle veille"
        b.saveWatchButton.text = "Enregistrer la veille"
        b.watchNameInput.setText("")
        Prefs.setSelectedRooms(this, emptySet())
        setSourceChecks(setOf("discord"))
        b.groupOnlyCheck.isChecked = true
        b.keywordsInput.setText("")
        b.keywordFilterCheck.isChecked = false
        b.periodSpinner.setSelection(0)
        b.contextCheck.isChecked = true
        b.watchSwitch.isChecked = false
        b.watchIntervalSpinner.setSelection(1)
        b.roomsPickerContainer.visibility = View.GONE
        b.configPanel.visibility = View.VISIBLE
        updateAdvancedVisibility()
        renderRooms("")
        b.root.post { b.root.smoothScrollTo(0, b.configPanel.top) }
    }

    private fun renderSavedWatches() {
        b.savedWatchesContainer.removeAllViews()
        val watches = Prefs.savedWatches(this)
        if (watches.isEmpty()) {
            val empty = android.widget.TextView(this).apply {
                text = "Aucune veille enregistrée. Crée-en une pour retrouver ses réglages et l’automatiser."
                setPadding(4, 8, 4, 8)
            }
            b.savedWatchesContainer.addView(empty)
            return
        }

        watches.forEach { watch ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(4, 8, 4, 10)
            }

            val title = android.widget.TextView(this).apply {
                text = watch.name
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
            }
            val meta = android.widget.TextView(this).apply {
                val auto = if (watch.autoEnabled) "Auto ${watchIntervalLabel(watch.intervalHours)}" else "Manuelle"
                text = "${watchSourceLabel(watch)} • ${watchPeriodLabel(watch)} • $auto • ${watch.roomIds.size} conversation(s)"
            }

            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val run = Button(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "▶ Lancer"
                setOnClickListener {
                    applyWatchConfig(watch, showEditor = false)
                    loadWatch(watch.id)
                }
            }
            val edit = Button(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                text = "Modifier"
                setOnClickListener { applyWatchConfig(watch, showEditor = true) }
            }
            val del = Button(this).apply {
                text = "×"
                setOnClickListener {
                    WorkManager.getInstance(this@MainActivity).cancelUniqueWork(savedWorkName(watch.id))
                    Prefs.deleteWatch(this@MainActivity, watch.id)
                    if (activeWatchId == watch.id) closeEditor()
                    renderSavedWatches()
                }
            }
            actions.addView(run)
            actions.addView(edit)
            actions.addView(del)
            card.addView(title)
            card.addView(meta)
            card.addView(actions)
            b.savedWatchesContainer.addView(card)
        }
    }

    private fun saveCurrentWatch() {
        saveRoomSelection()
        val name = b.watchNameInput.text?.toString()?.trim().orEmpty()
        if (name.isBlank()) {
            toast("Donne un nom à la veille.")
            return
        }
        val rooms = Prefs.selectedRooms(this)
        if (rooms.isEmpty()) {
            toast("Choisis au moins une conversation.")
            return
        }
        val hours = WATCH_INTERVAL_HOURS[b.watchIntervalSpinner.selectedItemPosition.coerceIn(0, WATCH_INTERVAL_HOURS.lastIndex)]
        val id = activeWatchId ?: UUID.randomUUID().toString()
        val keywordText = if (b.keywordFilterCheck.isChecked) b.keywordsInput.text?.toString().orEmpty() else ""
        val watch = WatchConfig(
            id = id,
            name = name,
            roomIds = rooms,
            keywords = keywordText,
            periodIndex = currentPeriodCode(),
            includeContext = b.contextCheck.isChecked,
            autoEnabled = b.watchSwitch.isChecked,
            intervalHours = hours,
            protocols = currentProtocols(),
            groupOnly = b.groupOnlyCheck.isChecked
        )
        Prefs.saveWatch(this, watch)
        activeWatchId = id
        scheduleSavedWatch(watch)
        renderSavedWatches()
        b.configPanel.visibility = View.GONE
        toast("Veille « $name » enregistrée.")
    }

    private fun applyWatchConfig(watch: WatchConfig, showEditor: Boolean = true) {
        activeWatchId = watch.id
        b.editorTitle.text = "Modifier — ${watch.name}"
        b.saveWatchButton.text = "Enregistrer les modifications"
        b.watchNameInput.setText(watch.name)
        Prefs.setSelectedRooms(this, watch.roomIds)
        setSourceChecks(watch.protocols)
        b.groupOnlyCheck.isChecked = watch.groupOnly
        b.keywordsInput.setText(watch.keywords)
        b.keywordFilterCheck.isChecked = watch.keywords.isNotBlank()
        b.periodSpinner.setSelection(PERIOD_CODES.indexOf(watch.periodIndex).takeIf { it >= 0 } ?: 0)
        b.contextCheck.isChecked = watch.includeContext
        b.watchSwitch.isChecked = watch.autoEnabled
        b.watchIntervalSpinner.setSelection(
            WATCH_INTERVAL_HOURS.indexOf(watch.intervalHours).takeIf { it >= 0 } ?: 1
        )
        b.roomsPickerContainer.visibility = View.GONE
        b.configPanel.visibility = if (showEditor) View.VISIBLE else View.GONE
        updateAdvancedVisibility()
        renderRooms("")
        if (showEditor) b.root.post { b.root.smoothScrollTo(0, b.configPanel.top) }
    }

    private fun setSourceChecks(protocols: Set<String>) {
        b.sourceDiscord.isChecked = "discord" in protocols
        b.sourceWhatsapp.isChecked = "whatsapp" in protocols
        b.sourceTelegram.isChecked = "telegram" in protocols
        b.sourceSignal.isChecked = "signal" in protocols
        b.sourceSlack.isChecked = "slack" in protocols
        b.sourceGmessages.isChecked = "gmessages" in protocols
        b.sourceBeeper.isChecked = "beeper" in protocols || "matrix" in protocols
        b.sourceOther.isChecked = "other" in protocols
        if (protocols.isEmpty()) b.sourceDiscord.isChecked = true
    }

    private fun watchSourceLabel(watch: WatchConfig): String {
        val labels = watch.protocols.map {
            if (it == "other") "Autres" else protocolDisplayName(it)
        }.distinct()
        return if (labels.size <= 2) labels.joinToString("+") else "Multi-sources"
    }

    private fun watchPeriodLabel(watch: WatchConfig): String {
        val idx = PERIOD_CODES.indexOf(watch.periodIndex)
        return PERIOD_LABELS.getOrElse(idx) { "Période" }
    }

    private fun scheduleSavedWatch(watch: WatchConfig) {
        val wm = WorkManager.getInstance(this)
        val workName = savedWorkName(watch.id)
        if (!watch.autoEnabled) {
            wm.cancelUniqueWork(workName)
            return
        }

        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val data = Data.Builder().putString("watchId", watch.id).build()
        val req = PeriodicWorkRequestBuilder<WatchWorker>(watch.intervalHours.coerceAtLeast(1), TimeUnit.HOURS)
            .setInputData(data)
            .build()
        wm.enqueueUniquePeriodicWork(workName, ExistingPeriodicWorkPolicy.UPDATE, req)
    }

    private fun savedWorkName(id: String) = "beeper_saved_watch_$id"

    private fun watchIntervalLabel(hours: Long): String = when (hours) {
        1L -> "toutes les heures"
        6L -> "toutes les 6 h"
        12L -> "toutes les 12 h"
        24L -> "tous les jours"
        72L -> "tous les 3 jours"
        96L -> "tous les 4 jours"
        168L -> "toutes les semaines"
        else -> "toutes les $hours h"
    }

    private fun configureWatch(enabled: Boolean) {
        saveRoomSelection()
        Prefs.setKeywords(this, b.keywordsInput.text?.toString().orEmpty())
        Prefs.setAutoEnabled(this, enabled)
        val wm = WorkManager.getInstance(this)
        if (!enabled) {
            wm.cancelUniqueWork(WORK_NAME)
            return
        }
        if (Prefs.selectedRooms(this).isEmpty()) {
            b.watchSwitch.isChecked = false
            toast("Choisis au moins un salon avant d'activer la veille.")
            return
        }
        val hours = WATCH_INTERVAL_HOURS[b.watchIntervalSpinner.selectedItemPosition.coerceIn(0, WATCH_INTERVAL_HOURS.lastIndex)]
        Prefs.setIntervalHours(this, hours)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val req = PeriodicWorkRequestBuilder<WatchWorker>(hours, TimeUnit.HOURS).build()
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        toast("Veille activée ${watchIntervalLabel(hours)}.")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    companion object {
        const val WORK_NAME = "beeper_discord_watch"
        const val EXTRA_WATCH_ID = "watch_id"
        const val EXTRA_NOTIFICATION_SINCE = "notification_since"
        const val EXTRA_NOTIFICATION_UNTIL = "notification_until"
        const val EXTRA_AUTO_CHATGPT = "auto_chatgpt"

        private const val PERIOD_SINCE_LAST = 0
        private const val PERIOD_TODAY = 1
        private const val PERIOD_YESTERDAY = 2
        private const val PERIOD_7_DAYS = 3
        private const val PERIOD_30_DAYS = 4
        private const val PERIOD_ALL = 5
        private const val PERIOD_2_DAYS = 6
        private const val PERIOD_3_DAYS = 7

        private val PERIOD_CODES = listOf(
            PERIOD_SINCE_LAST,
            PERIOD_TODAY,
            PERIOD_YESTERDAY,
            PERIOD_2_DAYS,
            PERIOD_3_DAYS,
            PERIOD_7_DAYS,
            PERIOD_30_DAYS,
            PERIOD_ALL
        )

        private val KNOWN_PROTOCOLS = setOf(
            "discord", "whatsapp", "telegram", "signal",
            "slack", "gmessages", "beeper", "matrix"
        )

        private val WATCH_INTERVAL_HOURS = listOf(1L, 6L, 12L, 24L, 72L, 96L, 168L)
        private val WATCH_INTERVAL_LABELS = listOf(
            "Toutes les heures",
            "Toutes les 6 h",
            "Toutes les 12 h",
            "Tous les jours",
            "Tous les 3 jours",
            "Tous les 4 jours",
            "Toutes les semaines"
        )

        private val PERIOD_LABELS = listOf(
            "Depuis la dernière vérification",
            "Aujourd'hui",
            "Hier",
            "2 derniers jours",
            "3 derniers jours",
            "7 derniers jours",
            "30 derniers jours",
            "Tout l'historique Beeper"
        )
    }
}
