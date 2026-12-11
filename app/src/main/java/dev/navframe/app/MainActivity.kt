package dev.navframe.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.View
import android.widget.*
import dev.navframe.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Navigation-first phone UI. MapView renders service state; the TFT has its own native target. */
open class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observers: Job? = null
    private var searchJob: Job? = null
    private var positionWait: Job? = null
    private var importJob: Job? = null
    private var updateChecks: Job? = null
    private var updateTask: Job? = null
    private var updateDialog: AlertDialog? = null
    private val updatePreferences by lazy { AppUpdatePreferences(applicationContext) }
    private val updateChecker = AppUpdateChecker()
    private var lastImportedRoute: ImportedRoute? = null
    private var pendingImportUri: Uri? = null
    private var searchGeneration = 0L
    private var updatingDestination = false
    private val placeRepository by lazy { OfflinePlaceRepository(applicationContext) }
    private var placesJob: Job? = null
    private var placesGeneration = 0L
    private var placesDialog: AlertDialog? = null
    private var displayedPlaces: List<OfflinePlace> = emptyList()
    private val fuelFinder by lazy { createFuelFinder() }
    private val fuelPreferences by lazy { getSharedPreferences("fuel", MODE_PRIVATE) }
    private var fuelJob: Job? = null
    private var fuelGeneration = 0L
    private var fuelDialog: AlertDialog? = null
    private var service: TftService? = null
    private var bound = false
    private var phoneMap: PhoneMapView? = null
    private var uiStarted = false
    private var uiResumed = false
    private val ui by lazy { Ui(this) }
    private val regionalManager by lazy { RegionalPackManager(applicationContext) }
    private val DEFAULT_REGIONAL_CATALOG = "https://github.com/Dasemu/NavFrame/releases/download/offline-catalog/regional-catalog.json"
    private val regionalDownloads by lazy { RegionalDownloadManager(regionalManager) }
    private val offlineManager by lazy { OfflineMapManager(applicationContext) }
    private var offlineTask: Job? = null
    private var offlineDialog: AlertDialog? = null
    private var routeDialog: AlertDialog? = null
    private var positionNotice: TextView? = null
    private var positionNoticeHide: Runnable? = null
    private var startButton: Button? = null
    private var routeLoading: ProgressBar? = null
    private var retryRouteButton: Button? = null
    private var startRequested = false
    /** A GPS wait owned by [positionWait] keeps the route spinner on; see [updateRouteLoading]. */
    private var waitingForGps = false
    private val unifiedSearch by lazy { UnifiedPlaceSearch(placeRepository) }
    private val viewportPlaces by lazy { OfflineViewportController(scope, placeRepository, { displayedPlaces = it; phoneMap?.setPlaces(it) }) }
    private lateinit var stopButton: Button
    private lateinit var mapHost: FrameLayout
    private lateinit var searchQuery: EditText
    private lateinit var results: LinearLayout
    private lateinit var resultScroll: ScrollView
    private lateinit var hint: TextView
    private lateinit var guidance: TextView
    private lateinit var progress: TextView
    private lateinit var routeInfo: TextView
    private lateinit var weatherInfo: TextView
    private lateinit var connectionInfo: TextView
    private lateinit var permissionInfo: TextView
    private lateinit var credits: TextView
    private lateinit var origin: Spinner
    private lateinit var profileButton: Button
    private val motorcyclePreferences by lazy { getSharedPreferences("yamaha", MODE_PRIVATE) }
    private val routePreferences by lazy { getSharedPreferences("route_preferences", MODE_PRIVATE) }
    private var routeOptions = RouteOptions()
    private val visibleProfiles = listOf(RouteProfile.FASTEST, RouteProfile.AVOID_MOTORWAYS, RouteProfile.AVOID_UNPAVED)
    private var destination: GeoPoint? = null
    private var destinationName = ""
    /** Intermediate stops of the route being planned; in memory only, like the destination. */
    private var stops = RouteStops()
    /** Destination kept aside while the rider searches for a stop (typing clears the destination). */
    private var stopSearchReturn: Pair<GeoPoint, String>? = null
    private var stopsBox: LinearLayout? = null
    private var pickDialog: AlertDialog? = null
    private enum class Action { POSITION, CALCULATE, ROUTE, PREVIEW, CONNECT, CHANGE_CONNECT, IMPORT_ROUTE }
    private var pendingAction: Action? = null
    private val permissionsPreferences by lazy { getSharedPreferences("permissions", MODE_PRIVATE) }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as TftService.LocalBinder).service
            observeService()
            refreshPermissions()
            tryAutoConnect()
            pendingImportUri?.let { pendingImportUri = null; importRoute(it) }
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null; connectionInfo.text = "●  Yamaha · conectar" }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingAction = savedInstanceState?.getString("pending_action")?.let { value -> Action.entries.firstOrNull { it.name == value } }
        routeOptions = RouteOptions(profile = visibleProfiles.firstOrNull { it.name == routePreferences.getString("profile", "AVOID_UNPAVED") } ?: RouteProfile.AVOID_UNPAVED, avoidUnpaved = routePreferences.getBoolean("asphalt", true), avoidMotorways = routePreferences.getBoolean("highways", false))
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(13, 19, 25)) }
        mapHost = FrameLayout(this)
        root.addView(mapHost, FrameLayout.LayoutParams(-1, -1))
        credits = label("© OpenStreetMap", 10f).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3)); setBackgroundColor(0xCC17212D.toInt())
            contentDescription = "Créditos del mapa. Abrir información y licencias"
            setOnClickListener { showInfo() }
        }
        try { phoneMap = createPhoneMap(savedInstanceState?.getBundle("phone_map"))?.also { mapHost.addView(it.view, FrameLayout.LayoutParams(-1, -1)) } }
        catch (_: Exception) { mapHost.addView(label("Mapa no disponible en este dispositivo", 18f)) }
        val top = column().apply { setPadding(dp(12), dp(8), dp(12), 0) }
        val toolbar = row()
        connectionInfo = label("●  Yamaha · conectar", 14f).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL; minHeight = dp(48); setPadding(dp(14), 0, dp(10), 0); background = rounded(0xEE17212D.toInt(), 24); setTextColor(0xFFB5EADA.toInt())
            setOnClickListener { withPermissions(Action.CONNECT) }; contentDescription = "Estado Yamaha. Tocar para conectar"
        }
        toolbar.addView(connectionInfo, LinearLayout.LayoutParams(0, dp(48), 1f))
        toolbar.addView(button("☰") { showMenu() }.apply { contentDescription = "Abrir menú" }, LinearLayout.LayoutParams(dp(56), dp(48)))
        top.addView(toolbar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        val searchRow = row().apply { background = rounded(0xF217212D.toInt(), 18); elevation = dp(6).toFloat(); setPadding(dp(8), 0, dp(4), 0) }
        searchQuery = edit("Buscar calles y lugares").apply {
            background = null; setPadding(dp(8), 0, dp(4), 0); isSaveEnabled = false; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, action, _ -> if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) { searchDestination(); true } else false }
        }
        searchRow.addView(searchQuery, LinearLayout.LayoutParams(0, dp(56), 1f))
        searchRow.addView(button("⌕") { searchDestination() }.apply { contentDescription = "Buscar destino" }, LinearLayout.LayoutParams(dp(56), dp(56)))
        top.addView(searchRow)
        hint = label("", 13f).apply {
            maxLines = 2; visibility = View.GONE; background = rounded(0xEE17212D.toInt(), 12)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE }
                override fun afterTextChanged(s: android.text.Editable?) { }
            })
        }
        top.addView(hint)
        val radarNotice = label("", 14f).apply {
            visibility = View.GONE; maxLines = 2; setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(0xEE17212D.toInt(), 12)
            setTextColor(0xFFFFD180.toInt())
        }
        radarBanner = radarNotice
        top.addView(radarNotice)
        results = column().apply { setBackgroundColor(0xF217212D.toInt()) }
        resultScroll = ScrollView(this).apply { addView(results); visibility = View.GONE }
        top.addView(resultScroll, LinearLayout.LayoutParams(-1, dp(180)))
        root.addView(top, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
        searchQuery.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (updatingDestination) return
                cancelSearch(); importJob?.cancel(); positionWait?.cancel(); destination = null; destinationName = ""; routeDialog?.dismiss(); startButton?.isEnabled = false
                if (service?.hasActiveGuidance() != true) service?.selectSearchDestination()
                results.removeAllViews(); resultScroll.visibility = View.GONE; hint.text = ""
                searchOfflineSuggestions(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: android.text.Editable?) { }
        })
        guidance = label("", 20f); progress = label("", 14f); routeInfo = label("", 14f)
        weatherInfo = label("", 14f).apply { visibility = View.GONE }
        permissionInfo = label("", 12f)
        origin = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Desde mi ubicación", "Simulación (sin GPS)")) }
        profileButton = ui.secondaryButton(profileLabel()) { chooseProfile() }
        stopButton = button("Detener ruta") { positionWait?.cancel(); clearStops(); service?.stopRoute(); routeDialog?.dismiss(); hint.text = ""; stopButton.visibility = View.GONE }.apply { visibility = View.GONE; setTextColor(Color.WHITE); background = rounded(0xEEA83939.toInt(), 18) }
        root.addView(stopButton, FrameLayout.LayoutParams(-1, dp(56), android.view.Gravity.BOTTOM).apply { setMargins(dp(16), 0, dp(16), dp(28)) })
        root.addView(button("◎") { withPermissions(Action.POSITION) }.apply { contentDescription = "Centrar en mi posición y seguir el mapa"; background = rounded(0xFF50D5B6.toInt(), 28); setTextColor(0xFF0D191C.toInt()); elevation = dp(8).toFloat() }, FrameLayout.LayoutParams(dp(56), dp(56), android.view.Gravity.BOTTOM or android.view.Gravity.END).apply { setMargins(0, 0, dp(16), dp(104)) })
        root.addView(button("⛽") { showFuelStations() }.apply { contentDescription = "Buscar gasolineras abiertas y baratas"; textSize = 22f; background = rounded(0xEE17212D.toInt(), 28); elevation = dp(8).toFloat() }, FrameLayout.LayoutParams(dp(56), dp(56), android.view.Gravity.BOTTOM or android.view.Gravity.END).apply { setMargins(0, 0, dp(16), dp(172)) })
        positionNotice = label("", 13f).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = rounded(0xDD17212D.toInt(), 16)
            alpha = 0f; visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            if (Build.VERSION.SDK_INT >= 19) accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(positionNotice, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(24), 0, dp(24), dp(96)) })
        root.addView(credits, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.BOTTOM or android.view.Gravity.START).apply { setMargins(dp(8), 0, dp(8), dp(2)) })
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        setContentView(root)
    }
    private fun showMenu() {
        val box = ui.body()
        lateinit var dialog: AlertDialog
        fun item(title: String, subtitle: String? = null, action: () -> Unit) {
            if (box.childCount > 0) box.addView(ui.divider())
            box.addView(ui.settingRow(title, subtitle, value = null) { dialog.dismiss(); action() })
        }
        item("Gasolineras", "Abiertas y más baratas cerca") { showFuelStations() }
        item("Lugares cercanos", "Gasolina, talleres, comida…") { showPlaces() }
        item("Mapas offline") { showOfflineMaps() }
        item("Cargar ruta GPX") { chooseRouteFile() }
        item("Ajustes") { showSettings() }
        item("Buscar actualizaciones") { checkForUpdate(manual = true) }
        item("Información y licencias") { showInfo() }
        dialog = ui.dialog("NavFrame", box)
        dialog.show()
    }
    /** Allows UI behavior tests to run real Views without invoking the device-only JNI renderer. */
    protected open fun createPhoneMap(savedState: Bundle?): PhoneMapView? = PhoneMapView(this, savedState,
        onAttribution = { if (::credits.isInitialized) credits.text = compactAttribution(it) },
        onPlaceSelected = { chooseDestination(it.position, it.name, "© OpenStreetMap contributors") },
        onError = { hint.text = "Mapa no disponible · revisa Internet o el paquete offline" },
        onViewportChanged = { viewportPlaces.refresh(it) },
        onLongPress = { showMapPointSheet(it) }).also { it.setStops(stops.positions) }
    /** Overridable so UI tests can answer without network. */
    protected open fun createFuelFinder() = FuelStationFinder(cacheDir, { fuelPreferences.getString("tankerkoenig_key", null) })
    protected open fun hasReliablePosition(): Boolean = service?.hasFreshGpsFix() == true
    protected open fun recenterPhoneMap() { phoneMap?.recenter() }

    override fun onStart() { super.onStart(); uiStarted = true; phoneMap?.onStart(); bound = bindService(Intent(this, TftService::class.java), connection, Context.BIND_AUTO_CREATE) }
    override fun onResume() { super.onResume(); uiResumed = true; phoneMap?.onResume(); refreshPermissions(); tryAutoConnect(); startUpdateChecks() }
    override fun onPause() { uiResumed = false; updateChecks?.cancel(); updateChecks = null; phoneMap?.onPause(); super.onPause() }
    override fun onStop() { uiStarted = false; hidePositionNotice(); placesDialog?.dismiss(); placesJob?.cancel(); placesGeneration++; fuelDialog?.dismiss(); fuelJob?.cancel(); fuelGeneration++; viewportPlaces.cancel(); service?.setPhoneVisible(false); cancelSearch(); positionWait?.cancel(); observers?.cancel(); if (bound) unbindService(connection); bound = false; service = null; phoneMap?.onStop(); super.onStop() }
    override fun onDestroy() { hidePositionNotice(); routeDialog?.dismiss(); pickDialog?.dismiss(); updateDialog?.dismiss(); viewportPlaces.cancel(); scope.cancel(); phoneMap?.onDestroy(); phoneMap = null; super.onDestroy() }
    override fun onLowMemory() { super.onLowMemory(); phoneMap?.onLowMemory() }
    override fun onSaveInstanceState(outState: Bundle) { val map = Bundle(); phoneMap?.onSaveInstanceState(map); outState.putBundle("phone_map", map); pendingAction?.let { outState.putString("pending_action", it.name) }; super.onSaveInstanceState(outState) }
    private var radarBanner: TextView? = null
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == AppUpdateInstaller.ACTION_STATUS) handleInstallStatus(intent)
    }
    /** Checks GitHub Releases while the phone UI is visible, at most every few hours, outside active guidance. */
    private fun startUpdateChecks() {
        if (BuildConfig.DEBUG || updateChecks?.isActive == true) return
        updateChecks = scope.launch {
            while (isActive) {
                if (updatePreferences.checkDue()) checkForUpdate(manual = false)
                delay(15 * 60 * 1000L)
            }
        }
    }
    private fun guidanceActive(): Boolean = service?.navigationState?.value?.navigationStatus in setOf(NavigationStatus.NAVIGATING, NavigationStatus.OFF_ROUTE, NavigationStatus.REROUTING, NavigationStatus.GPS_LOST)
    private fun checkForUpdate(manual: Boolean) {
        if (manual && BuildConfig.DEBUG) { showUpdateMessage("Actualizaciones", "Esta es una compilación de depuración: su firma no admite instalar encima la release. Descarga la release desde GitHub."); return }
        if (updateTask?.isActive == true || updateDialog?.isShowing == true) { if (manual) hint.text = "Ya hay una actualización en curso"; return }
        if (!manual && guidanceActive()) return
        if (manual) hint.text = "Buscando actualizaciones…"
        updateTask = scope.launch {
            val release = try { updateChecker.latest().also { updatePreferences.markChecked() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (manual) { hint.text = ""; showUpdateMessage("Actualizaciones", error.message ?: "No se pudo consultar GitHub") }; return@launch }
            if (manual) hint.text = ""
            val installed = BuildConfig.VERSION_CODE.toLong()
            when {
                release == null || release.versionCode <= installed -> if (manual) showUpdateMessage("Actualizaciones", "Tienes la última versión: NavFrame ${BuildConfig.VERSION_NAME}.")
                manual || (updatePreferences.shouldOffer(release, installed) && !guidanceActive() && uiResumed) -> offerUpdate(release)
            }
        }
    }
    private fun offerUpdate(release: AppRelease) {
        updateDialog = AlertDialog.Builder(this).setTitle("Nueva versión disponible")
            .setMessage("NavFrame ${release.versionName} está publicada (tienes ${BuildConfig.VERSION_NAME}). Se descarga desde GitHub, se comprueba y Android te pide confirmar la instalación. Mapas y ajustes se conservan.")
            .setPositiveButton("Actualizar") { _, _ -> downloadUpdate(release) }
            .setNegativeButton("Más tarde") { _, _ -> updatePreferences.postpone(release) }
            .setNeutralButton("Novedades") { _, _ -> openUrl(release.pageUrl) }
            .create().also { it.show() }
    }
    private fun downloadUpdate(release: AppRelease) {
        if (!packageManager.canRequestPackageInstalls()) {
            updateDialog = AlertDialog.Builder(this).setTitle("Permitir actualizaciones")
                .setMessage("Android necesita que permitas a NavFrame instalar aplicaciones. Actívalo y vuelve a pulsar Actualizar.")
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    catch (_: ActivityNotFoundException) { openAppSettings() }
                }
                .setNegativeButton("Cancelar", null).create().also { it.show() }
            return
        }
        val progress = AlertDialog.Builder(this).setTitle("Descargando NavFrame ${release.versionName}").setMessage("0 %").setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ -> updateTask?.cancel() }.create().also { it.show() }
        updateDialog = progress
        updateTask = scope.launch {
            try {
                val target = java.io.File(java.io.File(cacheDir, "updates").apply { listFiles()?.filter { it.name != release.apkName }?.forEach { it.delete() } }, release.apkName)
                val apk = updateChecker.download(release, target) { percent -> runOnUiThread { progress.setMessage("$percent %") } }
                progress.dismiss()
                withContext(Dispatchers.IO) { AppUpdateInstaller.install(applicationContext, apk) }
            } catch (cancelled: CancellationException) { progress.dismiss(); throw cancelled }
            catch (error: Exception) { progress.dismiss(); showUpdateMessage("No se pudo actualizar", error.message ?: "Error al descargar la actualización") }
        }
    }
    private fun handleInstallStatus(intent: Intent) {
        when (val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_FAILURE)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                startActivity(confirm)
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> Unit
            android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED -> hint.text = "Actualización cancelada"
            android.content.pm.PackageInstaller.STATUS_FAILURE_CONFLICT, android.content.pm.PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                showUpdateMessage("No se pudo actualizar", "La versión instalada tiene otra firma (por ejemplo, una compilación de depuración). Desinstálala e instala la release desde GitHub.")
            else -> showUpdateMessage("No se pudo actualizar", intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "El instalador devolvió el estado $status")
        }
    }
    private fun showUpdateMessage(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        updateDialog = AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("Cerrar", null).create().also { it.show() }
    }
    private fun observeService() {
        observers?.cancel()
        val current = service ?: return
        phoneMap?.loadStyle(current.mapSource()); phoneMap?.refreshPlaces(); credits.text = compactAttribution(current.mapSource().attribution)
        observers = scope.launch {
            launch { current.radarAlert.collect { alert ->
                radarBanner?.text = alert.orEmpty()
                radarBanner?.visibility = if (alert == null) View.GONE else View.VISIBLE
            } }
            launch { current.connectionState.collect { connectionInfo.text = "●  Yamaha · " + when(it) { ConnectionState.CONNECTED -> "conectada"; ConnectionState.CONNECTING, ConnectionState.HANDSHAKING -> "conectando"; ConnectionState.ERROR -> "reintentar"; else -> "conectar" } } }
            launch { current.routeWeather.collect { text ->
                weatherInfo.text = text.orEmpty()
                weatherInfo.visibility = if (text == null) View.GONE else View.VISIBLE
                weatherInfo.setTextColor(if (text?.startsWith("⚠") == true) 0xFFFFD180.toInt() else routeInfo.currentTextColor)
            } }
            launch { current.routeInfo.collect { routeInfo.text = it; startButton?.isEnabled = current.hasPreparedRoute(); updateRouteLoading(); retryRouteButton?.visibility = if (it.startsWith("No se pudo") || it.startsWith("Tiempo de espera")) View.VISIBLE else View.GONE; dismissStartedRouteSheet(current) } }
            launch { current.navigationState.collect { state ->
                phoneMap?.update(state)
                stopButton.visibility = if (current.hasActiveGuidance()) View.VISIBLE else View.GONE
                if (state.navigationStatus == NavigationStatus.ARRIVED && !stops.isEmpty) clearStops()
                dismissStartedRouteSheet(current)

                val demo = current.navigationMode.value == NavigationMode.MAP_DEMO || current.navigationMode.value == NavigationMode.DEMO
                guidance.text = when (state.navigationStatus) {
                    NavigationStatus.GPS_LOST -> if (current.hasFreshGpsFix()) "Posición aproximada · esperando precisión para guiar" else "Sin ubicación reciente"
                    NavigationStatus.REROUTING -> "Recalculando ruta…"
                    NavigationStatus.OFF_ROUTE -> "Fuera de ruta"
                    NavigationStatus.ARRIVED -> "Has llegado al destino"
                    NavigationStatus.ROUTE_PREVIEW -> "Vista previa de ruta"
                    NavigationStatus.IDLE -> "Listo para navegar"
                    else -> state.nextManeuver?.instruction ?: if (state.route == null) "GPS listo · elige un destino" else if (state.route?.let { it.imported && it.maneuvers.isEmpty() } == true) "Sigue el trazado GPX" else "Continúa por la ruta"
                }.let { if (demo) "Simulación · $it" else it }
                val next = state.distanceToNextManeuverMeters?.let { "$it m" } ?: ""
                val remaining = state.remainingDistanceMeters?.let { "%.1f km restantes".format(java.util.Locale.ROOT, it / 1000.0) } ?: ""
                val eta = state.etaEpochMillis?.let { "ETA " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(java.util.Date(it)) } ?: ""
                val accuracy = state.accuracyMeters?.takeIf { it.isFinite() }?.let { "${if (it > AndroidLocationProvider.GUIDANCE_ACCURACY_METERS) "Ubicación aproximada" else "Ubicación"} ±${it.toInt()} m" } ?: ""
                val heading = if (!demo) state.bearing.takeIf { it.isFinite() }?.let { "${if (current.usesCompassHeading()) "Brújula" else "Rumbo GPS"} ${it.toInt()}°" } ?: "" else ""
                progress.text = listOf(next, remaining, eta, accuracy, heading).filter { it.isNotEmpty() }.joinToString(" · ")
            } }
        }
    }
    private fun withPermissions(action: Action) {
        if (service == null) { hint.text = "NavFrame se está iniciando · inténtalo de nuevo"; return }
        val needsLocation = action == Action.IMPORT_ROUTE || action == Action.POSITION || (action == Action.CALCULATE && origin.selectedItemPosition == 0) || (action == Action.ROUTE && service?.routeUsesGps() == true)
        val required = mutableListOf<String>()
        if ((action == Action.CONNECT || action == Action.CHANGE_CONNECT) && Build.VERSION.SDK_INT >= 31) required += Manifest.permission.BLUETOOTH_CONNECT
        if (needsLocation) required += Manifest.permission.ACCESS_FINE_LOCATION
        val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        val blocked = missing.any { permissionsPreferences.getBoolean(it, false) && !shouldShowRequestPermissionRationale(it) }
        if (blocked) { AlertDialog.Builder(this).setTitle("Permiso necesario").setMessage("Activa ubicación precisa o dispositivos cercanos para esta función. Puedes seguir explorando mapas y usando la simulación.").setPositiveButton("Abrir ajustes") { _, _ -> openAppSettings() }.setNegativeButton("Cancelar", null).show(); return }
        val request = missing.toMutableList()
        if (missing.contains(Manifest.permission.ACCESS_FINE_LOCATION)) request += Manifest.permission.ACCESS_COARSE_LOCATION
        if ((action == Action.CONNECT || action == Action.CHANGE_CONNECT || ((action == Action.ROUTE || action == Action.IMPORT_ROUTE) && service?.routeUsesGps() == true)) && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !permissionsPreferences.getBoolean(Manifest.permission.POST_NOTIFICATIONS, false)) request += Manifest.permission.POST_NOTIFICATIONS
        if (request.isEmpty()) { perform(action); return }
        val ask = {
            pendingAction = action
            request.forEach { permissionsPreferences.edit().putBoolean(it, true).apply() }
            requestPermissions(request.distinct().toTypedArray(), 42)
        }
        if (missing.any { shouldShowRequestPermissionRationale(it) }) AlertDialog.Builder(this).setTitle("Permisos de navegación").setMessage("GPS precisa tu posición para guiarte; Bluetooth conecta la Yamaha. La sesión usa una notificación mientras navegas.").setPositiveButton("Continuar") { _, _ -> ask() }.setNegativeButton("Cancelar", null).show() else ask()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 42) return
        val action = pendingAction; pendingAction = null
        refreshPermissions()
        val needsFine = action == Action.IMPORT_ROUTE || action == Action.POSITION || (action == Action.CALCULATE && origin.selectedItemPosition == 0) || (action == Action.ROUTE && service?.routeUsesGps() == true)
        val allowed = (!needsFine || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) && ((action != Action.CONNECT && action != Action.CHANGE_CONNECT) || Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
        if (action != null && allowed) perform(action) else hint.text = "Permiso denegado · puedes concederlo en los ajustes de la app."
    }
    private fun refreshPermissions() {
        if (!::permissionInfo.isInitialized) return
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) missing += "GPS preciso"
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) missing += "Bluetooth"
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) missing += "notificaciones"
        permissionInfo.text = if (missing.isEmpty()) "Permisos listos" else "Falta ${missing.joinToString(", ")} · tocar para ajustes"
        service?.recheckPermissions()
        service?.setPhoneVisible(uiStarted && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)
    }
    private fun perform(action: Action) {
        when (action) {
            Action.POSITION -> {
                val current = service
                current?.setPhoneVisible(true)
                if (hasReliablePosition()) { hidePositionNotice(); recenterPhoneMap() }
                else showPositionNotice(when {
                    current == null || !current.isGpsSessionActive() && current.navigationState.value.accuracyMeters == null -> "Buscando señal GPS…"
                    current.navigationState.value.accuracyMeters?.let { !it.isFinite() || it > AndroidLocationProvider.MAP_ACCURACY_METERS } == true -> "Señal GPS poco precisa"
                    else -> "Esperando una posición GPS reciente"
                })
            }
            Action.CONNECT -> if (!connectRemembered(false)) chooseMotorcycle()
            Action.CHANGE_CONNECT -> chooseMotorcycle()
            Action.CALCULATE -> calculateRoute()
            Action.IMPORT_ROUTE -> startImportedRoute()
            Action.ROUTE, Action.PREVIEW -> {
                if (action == Action.ROUTE && service?.hasPreparedRoute() != true) return
                if (action == Action.ROUTE && service?.routeUsesGps() == true && service?.hasGuidanceGpsFix() != true) { startWhenGuidanceReady("Esperando GPS preciso para iniciar la ruta…") { perform(Action.ROUTE) }; return }
                if (action == Action.ROUTE) startRequested = true
                if (action == Action.PREVIEW) service?.previewPreparedRoute()
                else if (service?.routeUsesGps() == true) try { startForegroundService(Intent(this, TftService::class.java).setAction(TftService.ACTION_ROUTE_GPS).putExtra(TftService.EXTRA_PREVIEW, action == Action.PREVIEW)) } catch (_: RuntimeException) { hint.text = "No se pudo iniciar · revisa permisos de ubicación" }
                else service?.startRoute(action == Action.PREVIEW)
                if (action == Action.ROUTE && service?.hasActiveGuidance() == true) routeDialog?.dismiss()
            }
        }
    }
    private fun showPositionNotice(message: String) {
        val notice = positionNotice ?: return
        positionNoticeHide?.let(notice::removeCallbacks)
        positionNoticeHide = null
        notice.text = message
        notice.visibility = View.VISIBLE
        notice.animate().cancel(); notice.alpha = 0f
        notice.animate().alpha(1f).setDuration(140).start()
        val hide = Runnable {
            notice.animate().alpha(0f).setDuration(220).withEndAction { if (notice.alpha == 0f) notice.visibility = View.GONE }.start()
            positionNoticeHide = null
        }
        positionNoticeHide = hide
        notice.postDelayed(hide, 2600)
    }
    private fun hidePositionNotice() {
        positionNotice?.let { notice ->
            positionNoticeHide?.let(notice::removeCallbacks)
            positionNoticeHide = null
            notice.animate().cancel(); notice.alpha = 0f; notice.visibility = View.GONE
        }
    }
    private fun startGps() {
        try { startForegroundService(Intent(this, TftService::class.java).setAction(TftService.ACTION_MAP_GPS)) }
        catch (_: RuntimeException) { hint.text = "No se pudo iniciar GPS · revisa permisos y ajustes de ubicación" }
    }
    private fun calculateRoute() {
        positionWait?.cancel()
        val target = destination ?: run { hint.text = "Elige primero un resultado de búsqueda"; return }
        val current = service ?: return
        startButton?.isEnabled = false
        if (origin.selectedItemPosition == 1) { current.calculateRoute(target, true, current.routingEndpoint(), routeOptions, stops.positions); return }
        if (current.hasFreshGpsFix()) { current.calculateRoute(target, false, current.routingEndpoint(), routeOptions, stops.positions); return }
        current.setPhoneVisible(true); hint.text = "Esperando una posición GPS reciente…"; routeInfo.text = "Esperando una posición GPS reciente…"
        positionWait?.cancel()
        waitingForGps = true; updateRouteLoading()
        positionWait = scope.launch {
            val self = coroutineContext.job
            try {
                withTimeout(20_000) { current.gpsReady.first { it && current.hasFreshGpsFix() } }
                ensureActive()
                current.calculateRoute(target, false, current.routingEndpoint(), routeOptions, stops.positions)
            } catch (_: TimeoutCancellationException) { hint.text = "Sin GPS · activa ubicación y prueba de nuevo"; routeInfo.text = hint.text; retryRouteButton?.visibility = View.VISIBLE }
            // Cancelled by another action too: the spinner must never outlive its wait.
            finally { finishGpsWait(self) }
        }
    }
    private fun chooseRouteFile() {
        importJob?.cancel(); positionWait?.cancel()
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                // GPX providers use several MIME types, including application/octet-stream.
                type = "*/*"
            }, 76)
        } catch (_: ActivityNotFoundException) { hint.text = "No hay selector de archivos disponible" }
    }
    private fun importRoute(uri: Uri) {
        importJob?.cancel()
        positionWait?.cancel()
        hint.text = "Leyendo ruta GPX…"
        importJob = scope.launch {
            try {
                val imported = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use(GpxRouteImporter::parse)
                        ?: throw java.io.IOException("No se puede abrir el archivo")
                }
                ensureActive()
                val current = service ?: run { hint.text = "Servicio no disponible · vuelve a cargar el GPX"; return@launch }
                cancelSearch(); routeDialog?.dismiss()
                lastImportedRoute = imported
                destination = null; destinationName = ""
                hint.text = ""
                showImportedRouteSheet(imported.name)
                prepareImported(current, imported)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                // Parser messages contain no coordinates, file paths or document contents.
                hint.text = if (error is IllegalArgumentException) error.message ?: "GPX no válido" else "No se pudo leer el GPX · revisa el archivo y su acceso"
            }
        }
    }
    /** Road-routes GPX stops first; navigation starts automatically once a route is ready. */
    private fun prepareImported(current: TftService, imported: ImportedRoute) {
        current.calculateImportedStops(imported) { if (lastImportedRoute === imported && routeDialog?.isShowing == true) withPermissions(Action.IMPORT_ROUTE) }
    }
    private fun showImportedRouteSheet(name: String?) {
        routeDialog?.dismiss()
        (routeInfo.parent as? android.view.ViewGroup)?.removeView(routeInfo)
        val box = column().apply { setPadding(dp(20), dp(16), dp(20), dp(16)) }
        box.addView(label(name ?: "Ruta GPX", 20f))
        box.addView(routeInfo)
        (weatherInfo.parent as? android.view.ViewGroup)?.removeView(weatherInfo)
        box.addView(weatherInfo)
        routeLoading = ProgressBar(this).apply { visibility = View.GONE }
        box.addView(routeLoading)
        retryRouteButton = button("Reintentar") {
            val current = service ?: return@button
            // A GPS-wait timeout keeps the calculated route: only restart navigation.
            if (current.hasPreparedRoute()) withPermissions(Action.IMPORT_ROUTE) else lastImportedRoute?.let { prepareImported(current, it) }
        }.apply { visibility = View.GONE }
        box.addView(retryRouteButton)
        startButton = button("Iniciar navegación") { withPermissions(Action.IMPORT_ROUTE) }
        box.addView(startButton)
        val dialog = AlertDialog.Builder(this).setView(box).setNegativeButton("Cerrar", null).create()
        dialog.setOnDismissListener { positionWait?.cancel(); startRequested = false }
        routeDialog = dialog
        dialog.show()
    }
    private fun startImportedRoute() {
        val current = service ?: return
        if (!current.preparedRouteIsImported()) { hint.text = "Vuelve a cargar la ruta GPX"; return }
        startWhenGuidanceReady("Esperando GPS preciso para iniciar el GPX…") {
            if (!current.preparedRouteIsImported()) return@startWhenGuidanceReady
            // The approach leg reports "Calculando…" through routeInfo, which drives the spinner.
            current.prepareImportedApproach { approached ->
                updateRouteLoading()
                if (!approached) hint.text = "No se pudo calcular el camino hasta el inicio del GPX · dirígete al primer punto"
                // The sheet may have been closed while the leg was calculated: then do not start.
                if (routeDialog?.isShowing == true && current.preparedRouteIsImported()) perform(Action.ROUTE)
            }
        }
    }
    /** Coarse first fixes are common: wait for guidance accuracy instead of refusing to start. */
    private fun startWhenGuidanceReady(message: String, start: () -> Unit) {
        val current = service ?: return
        positionWait?.cancel()
        if (current.hasGuidanceGpsFix()) { start(); return }
        current.setPhoneVisible(true)
        hint.text = message
        startButton?.isEnabled = false
        waitingForGps = true; updateRouteLoading()
        positionWait = scope.launch {
            val self = coroutineContext.job
            try {
                withTimeout(60_000) {
                    // Map readiness stays true while accuracy improves from 100 m to 25 m.
                    while (!current.hasGuidanceGpsFix()) delay(200)
                }
            } catch (_: TimeoutCancellationException) {
                hint.text = "Sin GPS preciso · activa ubicación y pulsa Iniciar de nuevo"
                return@launch
            } finally { if (finishGpsWait(self)) startButton?.isEnabled = current.hasPreparedRoute() }
            ensureActive()
            hint.text = ""
            start()
        }
    }
    /**
     * One rule for the route spinner: on while a GPS wait or a route calculation is pending.
     * Separate show/hide calls left it spinning forever when a wait was cancelled by another action.
     */
    private fun updateRouteLoading() {
        val calculating = service?.routeInfo?.value?.startsWith("Calculando") == true
        routeLoading?.visibility = if (waitingForGps || calculating) View.VISIBLE else View.GONE
    }
    /** Ends the GPS wait [job] unless a newer one replaced it; true when [job] still owned it. */
    private fun finishGpsWait(job: Job): Boolean {
        if (positionWait !== job) return false
        waitingForGps = false; updateRouteLoading()
        return true
    }
    /** Start is asynchronous for GPS routes: close the sheet once guidance is really running. */
    private fun dismissStartedRouteSheet(current: TftService) {
        if (startRequested && current.hasActiveGuidance()) { startRequested = false; routeDialog?.dismiss() }
    }
    private fun cancelSearch() { searchGeneration++; searchJob?.cancel(); searchJob = null }
    private fun searchDestination() {
        positionWait?.cancel()
        cancelSearch(); results.removeAllViews(); resultScroll.visibility = View.GONE
        val query = searchQuery.text.toString(); val generation = searchGeneration
        val endpoint = getSharedPreferences("geocoder", MODE_PRIVATE).getString("endpoint", NominatimGeocoder.DEFAULT_ENDPOINT) ?: NominatimGeocoder.DEFAULT_ENDPOINT
        hint.text = "Buscando…"
        searchJob = scope.launch {
            try {
                val response = unifiedSearch.searchExplicit(searchCenter(), query, NominatimGeocoder(endpoint))
                val found = response.results
                ensureActive(); if (generation != searchGeneration) return@launch
                hint.text = if (found.isEmpty()) "Sin resultados · añade ciudad o dirección" else "Elige un destino · © OpenStreetMap contributors"
                resultScroll.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
                found.forEach { result -> results.addView(resultRow(result.name, result.position, result.sourceLabel, result.attribution)) }
            } catch (cancelled: CancellationException) { currentCoroutineContext().ensureActive(); hint.text = "Búsqueda sin respuesta · vuelve a pulsar Buscar" }
            catch (error: Exception) { if (generation == searchGeneration) hint.text = if (error is java.io.IOException && error.message?.startsWith("Proveedor") == true) error.message else "No se pudo buscar · revisa consulta, Internet y proveedor" }
        }
    }
    private fun searchCenter() = phoneMap?.center() ?: service?.navigationState?.value?.position?.takeIf { it != GeoPoint(0.0, 0.0) } ?: GeoPoint(43.36, -5.85)
    private fun searchOfflineSuggestions(query: String) {
        if (query.trim().length < 2) return
        val generation = searchGeneration
        searchJob = scope.launch {
            delay(250)
            val found = try { unifiedSearch.searchOffline(searchCenter(), query).take(20) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { emptyList() }
            ensureActive(); if (generation != searchGeneration) return@launch
            results.removeAllViews(); resultScroll.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
            found.forEach { result -> results.addView(resultRow(result.name, result.position, result.sourceLabel, result.attribution)) }
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus && uiResumed) tryAutoConnect() }
    private fun tryAutoConnect() {
        if (!uiResumed || service?.isRealSessionRequested() != false || !motorcyclePreferences.getBoolean("auto", true) || motorcyclePreferences.getBoolean("paused", false)) return
        connectRemembered(true)
    }
    private fun connectRemembered(automatic: Boolean, replace: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return false
        val address = motorcyclePreferences.getString("address", null) ?: return false
        try {
            val adapter = getSystemService(BluetoothManager::class.java).adapter ?: return false
            if (!adapter.isEnabled || adapter.bondedDevices.none { it.address == address }) return false
            if (service?.isRealSessionRequested() == true && !replace) return true
            if (!automatic) motorcyclePreferences.edit().putBoolean("paused", false).apply()
            startForegroundService(Intent(this, TftService::class.java).setAction(TftService.ACTION_REAL).putExtra(TftService.EXTRA_ADDRESS, address).putExtra(TftService.EXTRA_AUTO, automatic))
            return true
        } catch (_: RuntimeException) { hint.text = "No se pudo conectar Yamaha · revisa Bluetooth y permisos"; return false }
    }
    private fun profileLabel(): String = when (routeOptions.profile) { RouteProfile.FASTEST -> "Rápido"; RouteProfile.AVOID_MOTORWAYS -> "Evitar autopistas"; RouteProfile.TOURING -> "Paseo"; RouteProfile.AVOID_UNPAVED -> "Preferir asfalto" } + if (routeOptions.avoidUnpaved && routeOptions.profile != RouteProfile.AVOID_UNPAVED) " · asfalto" else ""
    private fun chooseProfile() {
        val box = column().apply { setPadding(dp(16), 0, dp(16), 0) }
        val select = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Rápido", "Evitar autopistas", "Preferir asfalto")); setSelection(visibleProfiles.indexOf(routeOptions.profile).coerceAtLeast(0)) }
        val asphalt = CheckBox(this).apply { text = "Priorizar asfalto"; isChecked = routeOptions.avoidUnpaved }
        val highways = CheckBox(this).apply { text = "Preferir menos autopistas"; isChecked = routeOptions.avoidMotorways }
        box.addView(select); box.addView(asphalt); box.addView(highways); box.addView(label("Son preferencias del servidor: no garantizan excluir autopistas o tierra. Revisa la ruta y las señales.", 14f))
        AlertDialog.Builder(this).setTitle("Perfil de ruta en moto").setView(box).setPositiveButton("Aplicar") { _, _ ->
            routeOptions = RouteOptions(visibleProfiles[select.selectedItemPosition], avoidUnpaved = asphalt.isChecked, avoidMotorways = highways.isChecked)
            routePreferences.edit().putString("profile", routeOptions.profile.name).putBoolean("asphalt", routeOptions.avoidUnpaved).putBoolean("highways", routeOptions.avoidMotorways).apply()
            profileButton.text = profileLabel()
            startButton?.isEnabled = false
            service?.invalidateRoutePlan()
            if (destination != null) withPermissions(Action.CALCULATE)
        }.setNegativeButton("Cancelar", null).show()
    }
    private fun chooseDestination(point: GeoPoint, name: String, attribution: String) {
        val current = service ?: run { hint.text = "NavFrame se está iniciando · inténtalo de nuevo"; return }
        cancelSearch(); importJob?.cancel(); positionWait?.cancel()
        updatingDestination = true
        try { searchQuery.setText(name.take(200)) } finally { updatingDestination = false }
        startRequested = false
        current.selectSearchDestination(); startButton?.isEnabled = false; destination = point; destinationName = name; stopSearchReturn = null
        hint.text = "Destino: $name · $attribution"
        results.removeAllViews(); resultScroll.visibility = View.GONE
        showRouteSheet()
        withPermissions(Action.CALCULATE)
    }
    /** Search result with a main action (destination) and a compact "+" to add it as an intermediate stop. */
    private fun resultRow(name: String, position: GeoPoint, source: String, attribution: String) = row().apply {
        addView(ui.listRow(name, source) { chooseDestination(position, name, attribution) }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(ui.secondaryButton("+") { addStop(position, name) }.apply { contentDescription = "Añadir como parada" }, LinearLayout.LayoutParams(dp(48), dp(48)))
    }
    /** Compact sheet for a long-pressed map point: go there or, with a route in progress, add it as a stop. */
    private fun showMapPointSheet(point: GeoPoint) {
        pickDialog?.dismiss()
        phoneMap?.showPick(point)
        var name = mapPointName(point)
        val title = label(name, 18f)
        val box = column().apply { setPadding(dp(16), dp(10), dp(16), dp(12)); addView(title) }
        box.addView(ui.primaryButton("Ir aquí") { pickDialog?.dismiss(); chooseDestination(point, name, "Punto elegido en el mapa") }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        if (destination != null || !stops.isEmpty || stopSearchReturn != null) box.addView(ui.secondaryButton("Añadir parada") { pickDialog?.dismiss(); addStop(point, name) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val dialog = AlertDialog.Builder(this).setView(box).setNegativeButton("Cancelar", null).create()
        dialog.setOnDismissListener { phoneMap?.showPick(null) }
        pickDialog = dialog; dialog.show()
        dialog.window?.apply { setBackgroundDrawable(rounded(0xFF17212D.toInt(), 24)); setGravity(android.view.Gravity.BOTTOM); setLayout(-1, -2) }
        // A nearby offline place gives a better name; no network lookup is made.
        scope.launch {
            val near = try { placeRepository.search(point, limit = 1).firstOrNull()?.takeIf { (it.distanceMeters ?: Double.MAX_VALUE) <= MAP_POINT_PLACE_RADIUS_METERS } }
                catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
            if (near != null && dialog.isShowing) { name = near.name; title.text = name }
        }
    }
    private fun addStop(point: GeoPoint, name: String) {
        val before = stops
        stops = stops.add(RouteStop(name.take(80), point))
        results.removeAllViews(); resultScroll.visibility = View.GONE
        if (stops === before) { hint.text = "Parada no añadida · máximo $MAX_INTERMEDIATE_STOPS paradas y no repetidas"; return }
        stopSearchReturn?.let { if (destination == null) { destination = it.first; destinationName = it.second } }
        stopSearchReturn = null
        if (destination == null) { phoneMap?.setStops(stops.positions); hint.text = "Parada ${stops.items.size}: $name · elige el destino final"; return }
        hint.text = "Parada ${stops.items.size}: $name"
        stopsChanged()
    }
    private fun clearStops() { stops = RouteStops(); stopSearchReturn = null; phoneMap?.setStops(emptyList()) }
    /** Any change to the stop list invalidates the prepared route and calculates a new one. */
    private fun stopsChanged() {
        phoneMap?.setStops(stops.positions)
        startButton?.isEnabled = false
        service?.invalidateRoutePlan()
        if (destination == null) return
        if (routeDialog?.isShowing == true) renderStops() else showRouteSheet()
        withPermissions(Action.CALCULATE)
    }
    private fun stopsSection(): View = column().also { stopsBox = it; renderStops() }
    private fun renderStops() {
        val box = stopsBox ?: return
        box.removeAllViews()
        if (!stops.isEmpty) box.addView(ui.sectionHeader("Paradas"))
        stops.items.forEachIndexed { index, stop ->
            fun small(text: String, description: String, enabled: Boolean, action: () -> Unit) = ui.textButton(text, action).apply { contentDescription = description; isEnabled = enabled; minWidth = dp(44); minimumWidth = dp(44); setPadding(dp(4), 0, dp(4), 0); alpha = if (enabled) 1f else 0.35f }
            val line = row().apply { gravity = android.view.Gravity.CENTER_VERTICAL }
            line.addView(label("${index + 1}. ${stop.name}", 14f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            line.addView(small("▲", "Subir parada ${index + 1}", index > 0) { stops = stops.move(index, -1); stopsChanged() })
            line.addView(small("▼", "Bajar parada ${index + 1}", index < stops.items.lastIndex) { stops = stops.move(index, 1); stopsChanged() })
            line.addView(small("✕", "Quitar parada ${index + 1}", true) { stops = stops.remove(index); stopsChanged() })
            box.addView(line)
        }
        box.addView(ui.textButton("+ Añadir parada") { beginStopSearch() })
    }
    /** Closes the sheet so the rider can search (+ on a result), long-press the map or pick a place. */
    private fun beginStopSearch() {
        stopSearchReturn = destination?.let { it to destinationName }
        routeDialog?.dismiss()
        updatingDestination = true
        try { searchQuery.setText("") } finally { updatingDestination = false }
        searchQuery.requestFocus()
        hint.text = "Busca la parada y pulsa + junto al resultado, o mantén pulsado en el mapa"
    }
    private fun compactAttribution(value: String): String = value.replace(" contributors", "").replace("Fuente online predeterminada incluida: ", "").take(150)
    private fun showRouteSheet() {
        routeDialog?.dismiss()
        (origin.parent as? android.view.ViewGroup)?.removeView(origin)
        (profileButton.parent as? android.view.ViewGroup)?.removeView(profileButton)
        (routeInfo.parent as? android.view.ViewGroup)?.removeView(routeInfo)
        val box = column().apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
        box.addView(label(destinationName, 22f))
        box.addView(stopsSection())
        box.addView(ui.sectionHeader("Perfil de ruta")); box.addView(profileButton)
        // Simulated origins are a developer tool; release builds always route from the GPS position.
        if (BuildConfig.DEBUG) { box.addView(ui.sectionHeader("Origen")); box.addView(origin) }
        var previousOrigin = origin.selectedItemPosition
        origin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (previousOrigin == position) return
                previousOrigin = position; startButton?.isEnabled = false; service?.invalidateRoutePlan(); withPermissions(Action.CALCULATE)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) { }
        }
        routeLoading = ProgressBar(this).apply { visibility = View.GONE; contentDescription = "Calculando ruta" }; box.addView(routeLoading)
        box.addView(routeInfo)
        (weatherInfo.parent as? android.view.ViewGroup)?.removeView(weatherInfo)
        box.addView(weatherInfo)
        retryRouteButton = ui.secondaryButton("Reintentar cálculo") { withPermissions(Action.CALCULATE) }.apply { visibility = View.GONE }; box.addView(retryRouteButton)
        startButton = ui.primaryButton("Iniciar") { withPermissions(Action.ROUTE) }.apply { isEnabled = service?.hasPreparedRoute() == true }; box.addView(startButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val dialog = AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(box) }).setNegativeButton("Cerrar", null).create()
        // Closing the sheet cancels a start still waiting for precise GPS: it must not begin later on its own.
        dialog.setOnDismissListener { if (routeDialog === dialog) { positionWait?.cancel(); startRequested = false } }
        routeDialog = dialog; dialog.show()
        dialog.window?.apply { setBackgroundDrawable(rounded(0xFF17212D.toInt(), 24)); setGravity(android.view.Gravity.BOTTOM); setLayout(-1, -2); setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(searchQuery.windowToken, 0)
        searchQuery.clearFocus()
    }
    private fun showPlaces() {
        placesDialog?.dismiss()
        val center = phoneMap?.center() ?: service?.navigationState?.value?.position?.takeIf { it != GeoPoint(0.0, 0.0) } ?: GeoPoint(43.36, -5.85)
        val box = ui.body()
        var selected: PlaceCategory? = null
        var markersHidden = false
        val toggle = ui.textButton("Ocultar marcadores") { }
        box.addView(ui.row().apply {
            addView(ui.caption("Cerca del centro del mapa", 13f), LinearLayout.LayoutParams(0, -2, 1f))
            addView(toggle, LinearLayout.LayoutParams(-2, dp(48)))
        })
        val query = ui.input("Buscar por nombre")
        box.addView(query)
        val chips = ui.row()
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        val status = ui.caption("Buscando…", 13f)
        val list = ui.column()
        box.addView(status); box.addView(list)
        box.addView(ui.caption("© OpenStreetMap contributors"))
        val dialog = ui.dialog("Lugares cercanos", box)
        placesDialog = dialog
        fun showMarkers(visible: Boolean) { markersHidden = !visible; toggle.text = if (visible) "Ocultar marcadores" else "Mostrar marcadores" }
        fun refresh(debounce: Boolean) {
            placesJob?.cancel(); val generation = ++placesGeneration
            val text = query.text.toString()
            val category = selected
            placesJob = scope.launch {
                try {
                    if (debounce) delay(250)
                    status.text = "Buscando…"
                    val found = placeRepository.search(center, category, text)
                    ensureActive(); if (generation != placesGeneration) return@launch
                    displayedPlaces = found; phoneMap?.setPlaces(found); showMarkers(true)
                    list.removeAllViews()
                    status.text = when {
                        !placeRepository.covers(center) -> "No hay datos de lugares para esta zona. Descarga una región en Mapas offline."
                        found.isEmpty() -> "Sin resultados"
                        else -> if (found.size == 1) "1 lugar" else "${found.size} lugares"
                    }
                    found.forEachIndexed { index, place ->
                        if (index > 0) list.addView(ui.divider())
                        list.addView(ui.listRow(place.name, listOfNotNull(place.category.labelSpanish, placeDistance(place), place.address).joinToString(" · ")) { showPlaceDetails(place) })
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (generation == placesGeneration) status.text = "No se pudieron leer los lugares. Ábrelos de nuevo." }
            }
        }
        fun renderChips() {
            chips.removeAllViews()
            (listOf<PlaceCategory?>(null) + PlaceCategory.entries).forEach { category ->
                chips.addView(ui.chip(category?.labelSpanish ?: "Todos", selected == category) { selected = category; renderChips(); refresh(false) }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            }
        }
        toggle.setOnClickListener {
            if (markersHidden) refresh(false)
            else { placesGeneration++; placesJob?.cancel(); displayedPlaces = emptyList(); phoneMap?.setPlaces(emptyList()); showMarkers(false) }
        }
        renderChips()
        query.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refresh(true) }
            override fun afterTextChanged(s: android.text.Editable?) { }
        })
        dialog.setOnDismissListener { placesGeneration++; placesJob?.cancel(); if (placesDialog === dialog) placesDialog = null }
        dialog.show(); refresh(false)
    }
    /**
     * Fuel stations near the rider (fresh GPS fix, otherwise the map centre): one tap on a row
     * navigates there, "+" adds it as a stop. Fuel type, sort and "open now" are remembered.
     */
    private fun showFuelStations() {
        fuelDialog?.dismiss()
        val gps = service?.takeIf { it.hasFreshGpsFix() }?.navigationState?.value?.position?.takeIf { it != GeoPoint(0.0, 0.0) }
        val center = gps ?: searchCenter()
        var fuel = FuelType.entries.firstOrNull { it.name == fuelPreferences.getString("type", null) } ?: FuelType.GASOLINE_95
        var sort = if (fuelPreferences.getString("sort", null) == FuelSort.NEAREST.name) FuelSort.NEAREST else FuelSort.CHEAPEST
        var openOnly = fuelPreferences.getBoolean("open_only", true)
        var loaded: FuelSearchResult? = null
        val box = ui.body()
        box.addView(ui.caption(if (gps != null) "Cerca de tu posición" else "Cerca del centro del mapa", 13f))
        val fuelChips = ui.row(); val filterChips = ui.row()
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(fuelChips) })
        box.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(filterChips) })
        val status = ui.caption("Buscando gasolineras…", 13f)
        val list = ui.column()
        val attribution = ui.caption("")
        box.addView(status); box.addView(list); box.addView(attribution)
        val dialog = ui.dialog("Gasolineras", box)
        fuelDialog = dialog
        fun saveChoices() = fuelPreferences.edit().putString("type", fuel.name).putString("sort", sort.name).putBoolean("open_only", openOnly).apply()
        fun render() {
            val result = loaded ?: return
            val now = java.time.LocalDateTime.now()
            var shown = selectFuelStations(result.stations, center, NEAR_FUEL_RADIUS_METERS, now, openOnly, sort)
            var radius = NEAR_FUEL_RADIUS_METERS
            if (shown.size < 3) { radius = WIDE_FUEL_RADIUS_METERS; shown = selectFuelStations(result.stations, center, radius, now, openOnly, sort) }
            list.removeAllViews()
            val radiusLabel = "${(radius / 1000).toInt()} km"
            status.text = listOfNotNull(
                when { shown.isEmpty() -> "Ninguna gasolinera${if (openOnly) " abierta" else ""} a menos de $radiusLabel"; shown.size == 1 -> "1 gasolinera · $radiusLabel"; else -> "${shown.size} gasolineras · $radiusLabel" },
                result.note,
            ).joinToString("\n")
            attribution.text = (shown.map { it.station.source }.distinct().ifEmpty { listOf(result.source) }.joinToString(" · ") { it.attribution }) + " · los horarios no tienen en cuenta festivos"
            val spain = java.util.Locale("es", "ES")
            shown.forEachIndexed { index, item ->
                val station = item.station
                if (index > 0) list.addView(ui.divider())
                val title = station.price?.let { "%.3f €  %s".format(spain, it, station.name) } ?: station.name
                val hours = when (item.openState) {
                    OpenState.OPEN -> item.closesAtMinute?.let { "Abierta hasta %02d:%02d".format(spain, it / 60, it % 60) } ?: "Abierta 24 h"
                    OpenState.CLOSED -> "Cerrada ahora"
                    OpenState.UNKNOWN -> "Horario no disponible"
                }
                val distance = if (item.distanceMeters < 1000) "${item.distanceMeters.toInt()} m" else "%.1f km".format(spain, item.distanceMeters / 1000)
                val subtitle = listOfNotNull(distance, hours, if (station.lowCost) "low-cost" else null, station.address).joinToString(" · ")
                list.addView(row().apply {
                    addView(ui.listRow(title, subtitle) { dialog.dismiss(); chooseDestination(station.position, station.name, result.source.attribution) }.apply { contentDescription = "$title. $subtitle. Tocar para ir" }, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(ui.secondaryButton("+") { dialog.dismiss(); addStop(station.position, station.name) }.apply { contentDescription = "Añadir ${station.name} como parada" }, LinearLayout.LayoutParams(dp(56), dp(56)))
                })
            }
            val places = shown.map { OfflinePlace(it.station.id, it.station.name, PlaceCategory.FUEL, it.station.position, it.station.address, it.station.hours, distanceMeters = it.distanceMeters) }
            displayedPlaces = places; phoneMap?.setPlaces(places)
        }
        fun load() {
            fuelJob?.cancel(); val generation = ++fuelGeneration
            loaded = null; list.removeAllViews(); status.text = "Buscando gasolineras…"
            val requested = fuel
            fuelJob = scope.launch {
                try {
                    val result = fuelFinder.find(center, requested)
                    ensureActive(); if (generation != fuelGeneration) return@launch
                    loaded = result; render()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (generation == fuelGeneration) status.text = "No se pudieron buscar gasolineras · revisa la conexión" }
            }
        }
        fun renderChips() {
            fuelChips.removeAllViews(); filterChips.removeAllViews()
            FuelType.entries.forEach { type ->
                fuelChips.addView(ui.chip(type.labelSpanish, fuel == type) { if (fuel != type) { fuel = type; saveChoices(); renderChips(); load() } }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            }
            filterChips.addView(ui.chip("Más baratas", sort == FuelSort.CHEAPEST) { sort = FuelSort.CHEAPEST; saveChoices(); renderChips(); render() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            filterChips.addView(ui.chip("Más cercanas", sort == FuelSort.NEAREST) { sort = FuelSort.NEAREST; saveChoices(); renderChips(); render() }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
            filterChips.addView(ui.chip("Abiertas", openOnly) { openOnly = !openOnly; saveChoices(); renderChips(); render() }, LinearLayout.LayoutParams(-2, -2))
        }
        renderChips()
        dialog.setOnDismissListener { fuelGeneration++; fuelJob?.cancel(); if (fuelDialog === dialog) fuelDialog = null }
        dialog.show(); load()
    }
    private fun placeDistance(place: OfflinePlace): String = place.distanceMeters?.let { if (it < 1000) "${it.toInt()} m" else "%.1f km".format(java.util.Locale.ROOT, it / 1000) } ?: "distancia no disponible"
    private fun showPlaceDetails(place: OfflinePlace) {
        val box = ui.body()
        box.addView(ui.caption(place.category.labelSpanish + " · " + placeDistance(place) + " en línea recta", 14f))
        place.address?.let { box.addView(ui.divider()); box.addView(ui.settingRow("Dirección", it, value = null) { }.apply { isClickable = false }) }
        place.openingHours?.let { box.addView(ui.divider()); box.addView(ui.settingRow("Horario", "$it\nNo se comprueba si está abierto ahora.", value = null) { }.apply { isClickable = false }) }
        place.website?.let { value ->
            val uri = runCatching { Uri.parse(value.trim()) }.getOrNull()
            if (uri?.scheme?.lowercase() in listOf("http", "https") && !uri?.host.isNullOrBlank()) { box.addView(ui.divider()); box.addView(ui.settingRow("Abrir web", uri?.host) { try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: ActivityNotFoundException) { hint.text = "No hay navegador disponible" } }) }
        }
        place.phone?.takeIf { it.length <= 100 && it.matches(Regex("[+0-9() .;/-]+")) }?.let { value -> box.addView(ui.divider()); box.addView(ui.settingRow("Llamar", value) { try { startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", value, null))) } catch (_: ActivityNotFoundException) { hint.text = "No hay aplicación de teléfono" } }) }
        box.addView(ui.caption("© OpenStreetMap contributors · los datos pueden faltar o haber cambiado."))
        AlertDialog.Builder(this).setTitle(place.name).setView(ui.scroll(box)).setPositiveButton("Elegir destino") { _, _ ->
            placesDialog?.dismiss()
            chooseDestination(place.position, place.name, "© OpenStreetMap contributors")
        }.setNeutralButton("Añadir parada") { _, _ -> placesDialog?.dismiss(); addStop(place.position, place.name) }.setNegativeButton("Cerrar", null).create().also { d -> d.window?.setBackgroundDrawable(ui.rounded(Ui.SURFACE, 24)) }.show()
    }
    private fun chooseMotorcycle() {
        try {
            val adapter = getSystemService(BluetoothManager::class.java).adapter
            if (adapter == null || !adapter.isEnabled) { hint.text = "Activa Bluetooth para conectar Yamaha"; startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return }
            val paired = adapter.bondedDevices.sortedBy { it.name ?: "" }
            if (paired.isEmpty()) { hint.text = "Empareja Yamaha en los ajustes Bluetooth"; startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return }
            AlertDialog.Builder(this).setTitle("Conectar Yamaha").setItems(paired.map { it.name ?: "Dispositivo emparejado" }.toTypedArray()) { _, which ->
                motorcyclePreferences.edit().putString("address", paired[which].address).putString("name", paired[which].name ?: "Yamaha").putBoolean("auto", true).putBoolean("paused", false).apply()
                connectRemembered(false, replace = true)
            }.setNegativeButton("Cerrar", null).setNeutralButton("Desconectar TFT") { _, _ -> service?.disconnect() }.show()
        } catch (_: SecurityException) { refreshPermissions(); hint.text = "Bluetooth necesita permiso de dispositivos cercanos" }
    }
    private fun languageName(selection: String): String =
        GuidanceLanguage.entries.firstOrNull { it.tag == selection }?.nativeName ?: "Idioma del sistema"
    private fun showSettings() {
        val current = service ?: return
        val content = ui.body()
        // Navigation: voice, language and alerts.
        content.addView(ui.sectionHeader("Navegación"))
        content.addView(ui.switchRow("Indicaciones de voz", null, current.voiceEnabled.value) { current.setVoiceEnabled(it) })
        content.addView(ui.divider())
        var languageRow: LinearLayout? = null
        languageRow = ui.settingRow("Idioma de voz y ruta", value = languageName(current.voiceLanguageSelection())) {
            val selections = listOf(NavigationVoicePreferences.SYSTEM) + GuidanceLanguage.entries.map { it.tag }
            val names = listOf("Idioma del sistema / System language") + GuidanceLanguage.entries.map { it.nativeName }
            AlertDialog.Builder(this).setTitle("Idioma de navegación / Navigation language")
                .setSingleChoiceItems(names.toTypedArray(), selections.indexOf(current.voiceLanguageSelection())) { dialog, index ->
                    current.setVoiceLanguage(selections[index])
                    hint.text = "Idioma guardado · se aplicará a la próxima ruta / Applies to the next route"
                    dialog.dismiss()
                    languageRow?.let { ui.valueOf(it)?.text = languageName(selections[index]) }
                }.setNegativeButton("Cerrar", null).show()
        }
        content.addView(languageRow)
        content.addView(ui.divider())
        val voiceRow = ui.settingRow("Voz de Android", current.voiceStatus.value, value = "›") {
            try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
            catch (_: ActivityNotFoundException) { openAppSettings() }
        }
        content.addView(voiceRow)
        content.addView(ui.divider())
        val alertPreferences = getSharedPreferences("navigation_alerts", MODE_PRIVATE)
        content.addView(ui.switchRow("Avisos de radares fijos", "Datos comunitarios de OpenStreetMap, incompletos. Comprueba la normativa y respeta siempre las señales.", alertPreferences.getBoolean("radars_enabled", TftService.RADARS_DEFAULT)) { alertPreferences.edit().putBoolean("radars_enabled", it).apply() })
        content.addView(ui.caption("Radares: © OpenStreetMap contributors · ODbL"))
        content.addView(ui.divider())
        content.addView(ui.switchRow("Aviso de tiempo en la ruta", "Antes de salir avisa de lluvia, niebla, tormenta, viento o frío. Envía a Open-Meteo unos pocos puntos de la ruta redondeados a unos 5 km, sin el origen ni el destino exactos.", alertPreferences.getBoolean(TftService.ROUTE_WEATHER_KEY, true)) { alertPreferences.edit().putBoolean(TftService.ROUTE_WEATHER_KEY, it).apply() })
        content.addView(ui.caption("Previsión: Open-Meteo.com · CC BY 4.0"))
        content.addView(ui.divider())
        content.addView(ui.switchRow("Aprender mi ritmo", "Ajusta el tiempo de llegada a cómo conduces tú, según el tipo de vía, la hora y las rutas que repites. Los datos se quedan en el móvil.", current.riderProfileEnabled()) { current.setRiderProfileEnabled(it) })
        content.addView(ui.divider())
        var profileRow: LinearLayout? = null
        profileRow = ui.settingRow("Borrar mi ritmo", current.riderProfileSummary(), value = null) {
            AlertDialog.Builder(this).setTitle("¿Borrar tu ritmo aprendido?")
                .setMessage("El tiempo de llegada volverá a ser el del servidor de rutas hasta que vuelvas a rodar con guiado.")
                .setPositiveButton("Borrar") { _, _ ->
                    current.clearRiderProfile()
                    profileRow?.let { ui.subtitleOf(it)?.text = current.riderProfileSummary() }
                    hint.text = "Ritmo borrado"
                }.setNegativeButton("Cancelar", null).show()
        }
        content.addView(profileRow)

        // Motorcycle display: TFT zoom and Yamaha connection.
        content.addView(ui.sectionHeader("Pantalla de la moto"))
        val zoomLabel = ui.caption("", 13f)
        fun showZoom(message: String = "") { zoomLabel.text = message.ifEmpty { if (current.tftZoomOffset == 0.0) "Automático según velocidad" else "Automático %+.1f".format(java.util.Locale("es", "ES"), current.tftZoomOffset) } }
        content.addView(column().apply {
            setPadding(dp(4), dp(8), dp(4), 0)
            addView(label("Zoom del mapa", 16f))
            addView(zoomLabel)
        })
        content.addView(ui.row().apply {
            setPadding(0, 0, 0, dp(8))
            addView(ui.secondaryButton("−") { current.adjustTftZoom(-1); showZoom(current.tftZoomInfo.value.takeIf { it.endsWith("mínimo") }.orEmpty()) }.apply { contentDescription = "Alejar mapa de la moto" }, LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(ui.secondaryButton("Auto") { current.adjustTftZoom(-(current.tftZoomOffset / TftCameraPolicy.ZOOM_STEP).toInt()); showZoom() }.apply { contentDescription = "Restablecer zoom automático de la moto" }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(8), 0, dp(8), 0) })
            addView(ui.secondaryButton("+") { current.adjustTftZoom(1); showZoom(current.tftZoomInfo.value.takeIf { it.endsWith("máximo") }.orEmpty()) }.apply { contentDescription = "Acercar mapa de la moto" }, LinearLayout.LayoutParams(0, dp(48), 1f))
        })
        showZoom()
        content.addView(ui.divider())
        val bikeRow = ui.settingRow("Yamaha", motorcyclePreferences.getString("name", null) ?: "Sin seleccionar", value = "Cambiar") { withPermissions(Action.CHANGE_CONNECT) }
        content.addView(bikeRow)
        content.addView(ui.divider())
        content.addView(ui.switchRow("Conectar automáticamente", null, motorcyclePreferences.getBoolean("auto", true)) { enabled -> motorcyclePreferences.edit().putBoolean("auto", enabled).apply(); if (enabled) { motorcyclePreferences.edit().putBoolean("paused", false).apply(); tryAutoConnect() } })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Desconectar", value = null) { service?.disconnect() })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Olvidar esta Yamaha", value = null) {
            service?.disconnect(); motorcyclePreferences.edit().remove("address").remove("name").apply(); hint.text = "Yamaha olvidada"
            ui.subtitleOf(bikeRow)?.text = "Sin seleccionar"
        })

        // Maps.
        content.addView(ui.sectionHeader("Mapas"))
        content.addView(ui.settingRow("Mapas offline", "Descargar regiones e importar paquetes") { showOfflineMaps() })

        // System.
        content.addView(ui.sectionHeader("Sistema"))
        content.addView(ui.settingRow("Permisos de NavFrame", permissionInfo.text.toString().replace(" · tocar para ajustes", "").ifEmpty { null }) { openAppSettings() })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Ajustes de ubicación") { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Batería", "Para navegar con la pantalla apagada, permite el uso sin restricciones (p. ej. en Xiaomi).") { try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: ActivityNotFoundException) { openAppSettings() } })

        content.addView(ui.divider().apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(20) })
        content.addView(ui.settingRow("Avanzado") { showAdvanced() })
        val dialog = ui.dialog("Ajustes", content)
        val voiceObserver = scope.launch { current.voiceStatus.collect { ui.subtitleOf(voiceRow)?.text = it } }
        dialog.setOnDismissListener { voiceObserver.cancel() }
        dialog.show()
    }
    /** Server and map-style addresses. Reachable only from Avanzado; one Save, one reset. */
    private fun showServers() {
        val current = service ?: return
        val geocoderPreferences = getSharedPreferences("geocoder", MODE_PRIVATE)
        val catalogPreferences = getSharedPreferences("regional_downloads", MODE_PRIVATE)
        val source = current.mapSource()
        val content = ui.body()
        content.addView(ui.caption("Cambiar estas direcciones puede dejar sin funcionar rutas, búsquedas o mapas. Todas deben usar HTTPS.", 13f))
        fun field(title: String, initial: String): EditText { content.addView(ui.fieldLabel(title)); return ui.input(title).apply { setText(initial); content.addView(this) } }
        val routeEndpoint = field("Servidor de rutas (Valhalla)", current.routingEndpoint())
        val geocoderEndpoint = field("Servidor de búsqueda (Nominatim)", geocoderPreferences.getString("endpoint", NominatimGeocoder.DEFAULT_ENDPOINT) ?: NominatimGeocoder.DEFAULT_ENDPOINT)
        val catalogUrl = field("Catálogo de regiones", catalogPreferences.getString("url", DEFAULT_REGIONAL_CATALOG) ?: DEFAULT_REGIONAL_CATALOG)
        val style = field("Estilo de mapa (vacío para el predeterminado)", if (source.uri.startsWith("asset://")) "" else source.uri)
        val tankerkoenig = field("Clave Tankerkönig (precios en Alemania, gratis en tankerkoenig.de)", fuelPreferences.getString("tankerkoenig_key", "") ?: "")
        content.addView(ui.caption("Créditos del proveedor: ${source.attribution} (no editables)"))
        lateinit var dialog: AlertDialog
        content.addView(ui.primaryButton("Guardar") {
            try {
                ValhallaRoutingEngine.validateEndpoint(routeEndpoint.text.toString()); NominatimGeocoder.validateEndpoint(geocoderEndpoint.text.toString())
                val address = catalogUrl.text.toString().trim()
                if (address.isNotEmpty()) RegionalDownloadManager.validateAddress(address)
                val fuelKey = tankerkoenig.text.toString().trim()
                require(fuelKey.isEmpty() || fuelKey.matches(Regex("[0-9a-fA-F-]{36}")))
                fuelPreferences.edit().putString("tankerkoenig_key", fuelKey).apply()
                getSharedPreferences("routing", MODE_PRIVATE).edit().putString("endpoint", routeEndpoint.text.toString().trim()).apply()
                geocoderPreferences.edit().putString("endpoint", geocoderEndpoint.text.toString().trim()).apply()
                catalogPreferences.edit().putString("url", address).apply()
                current.saveMapSource(style.text.toString(), source.attribution); phoneMap?.loadStyle(current.mapSource()); phoneMap?.refreshPlaces(); credits.text = compactAttribution(current.mapSource().attribution)
                hint.text = "Configuración guardada"
                dialog.dismiss()
            } catch (_: Exception) { hint.text = "Revisa las direcciones (HTTPS válidas) y la clave de Tankerkönig" }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        content.addView(ui.textButton("Restaurar valores predeterminados") {
            try {
                getSharedPreferences("routing", MODE_PRIVATE).edit().remove("endpoint").apply()
                geocoderPreferences.edit().remove("endpoint").apply()
                catalogPreferences.edit().remove("url").apply()
                current.saveMapSource("", source.attribution); phoneMap?.loadStyle(current.mapSource()); phoneMap?.refreshPlaces(); credits.text = compactAttribution(current.mapSource().attribution)
                hint.text = "Valores predeterminados restaurados"
                dialog.dismiss()
            } catch (_: Exception) { hint.text = "No se pudieron restaurar los valores" }
        }, LinearLayout.LayoutParams(-1, -2))
        dialog = ui.dialog("Servidores y fuentes de mapa", content, "Cancelar")
        dialog.show()
    }
    private fun showAdvanced() {
        val content = ui.body()
        content.addView(ui.settingRow("Servidores y fuentes de mapa", "Rutas, búsqueda, catálogo y estilo de mapa") { showServers() })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Destino por coordenadas") { coordinates() })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Diagnóstico del mapa TFT", "Estado e historial para soporte") { showMapDiagnostic() })
        content.addView(ui.divider())
        content.addView(ui.settingRow("Detener toda navegación", value = null) { service?.stopNavigation(); hint.text = "Navegación detenida" })
        if (BuildConfig.DEBUG) {
            content.addView(ui.sectionHeader("Herramientas de desarrollo"))
            fun tool(title: String, action: () -> Unit) { content.addView(ui.settingRow(title, value = null) { action() }); content.addView(ui.divider()) }
            tool("Conectar simulador TFT") { service?.connectFake() }
            tool("Prueba TFT nativa") { service?.sendTestFrame(false) }
            tool("Navegación sintética") { service?.startDemo() }
            tool("Mapa DEMO sin ruta") { service?.startDemo(true) }
            tool("Recalcular ruta GPS") { service?.requestReroute() }
            tool("Keepalive TFT…") {
                val intervals = longArrayOf(500, 1_000, 2_000)
                AlertDialog.Builder(this).setTitle("Keepalive TFT").setItems(arrayOf("0,5 s", "1 s", "2 s")) { _, which -> service?.setInterval(intervals[which]) }.setNegativeButton("Cerrar", null).show()
            }
            tool("Ver imagen TFT") {
                val preview = TftPreviewView(this); service?.lastFrame?.value?.let { preview.showFrame(it) }
                AlertDialog.Builder(this).setTitle("Imagen TFT 480 × 240").setView(preview).setPositiveButton("Cerrar", null).show()
            }
        }
        ui.dialog("Avanzado", content).show()
    }
    private fun coordinates() {
        val box = column(); val latitude = edit("Latitud"); val longitude = edit("Longitud"); box.addView(latitude); box.addView(longitude)
        AlertDialog.Builder(this).setTitle("Destino por coordenadas").setView(box).setPositiveButton("Elegir") { _, _ ->
            try { val point = GeoPoint(latitude.text.toString().replace(',', '.').toDouble(), longitude.text.toString().replace(',', '.').toDouble()); ValhallaRoutingEngine.validatePoint(point); positionWait?.cancel(); service?.selectSearchDestination(); destination = point; destinationName = "Destino por coordenadas"; hint.text = destinationName; showRouteSheet(); withPermissions(Action.CALCULATE) }
            catch (_: Exception) { hint.text = "Coordenadas fuera de rango" }
        }.setNegativeButton("Cancelar", null).show()
    }
    private fun showInfo() {
        val box = ui.body()
        box.addView(label("NavFrame ${BuildConfig.VERSION_NAME}", 20f))
        box.addView(ui.caption("Navegación en moto para la pantalla TFT de Yamaha, con mapas de OpenStreetMap.", 14f))
        box.addView(ui.sectionHeader("Datos y privacidad"))
        box.addView(ui.caption("Calcular rutas y buscar direcciones necesita conexión; los mapas y lugares de Asturias incluidos funcionan sin ella.", 13f))
        box.addView(ui.caption("La búsqueda online envía solo el texto escrito a Nominatim, no tu posición GPS. No escribas datos personales. Nominatim admite 1 petición por segundo y las respuestas se guardan en caché.", 13f))
        box.addView(ui.sectionHeader("Créditos"))
        box.addView(ui.caption("Mapa activo: ${service?.mapSource()?.attribution ?: ConfiguredMapDataSource.DEFAULT_ATTRIBUTION}", 13f))
        box.addView(ui.caption("Fuente online predeterminada: OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors.", 13f))
        box.addView(ui.caption("Asturias sin conexión: datos © OpenStreetMap contributors, extracto Geofabrik 28/09/2026, licencia ODbL. Tipografía Noto Sans, SIL OFL 1.1.", 13f))
        box.addView(ui.caption("NaviLite adaptado de Pillion · PolyForm Noncommercial 1.0.0\nRequired Notice: Copyright 2026 the Pillion authors", 13f))
        AlertDialog.Builder(this).setTitle("Información y licencias").setView(ui.scroll(box)).setPositiveButton("Cerrar", null).setNeutralButton("Licencias") { _, _ -> showLicenses() }.setNegativeButton("Política de búsqueda") { _, _ -> openUrl("https://operations.osmfoundation.org/policies/nominatim/") }.create()
            .also { d -> d.setOnShowListener { d.window?.setBackgroundDrawable(ui.rounded(Ui.SURFACE, 24)) } }.show()
    }
    private fun showMapDiagnostic() {
        scope.launch {
            val current = service?.diagnosticReport() ?: "Servicio no disponible · el historial guardado sigue accesible."
            val history = withContext(Dispatchers.IO) { MapDiagnosticHistory(applicationContext).report() }
            val report = "$current\n\n$history"
            AlertDialog.Builder(this@MainActivity).setTitle("Diagnóstico TFT").setMessage(report).setPositiveButton("Cerrar", null)
                .setNeutralButton("Compartir") { _, _ -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), "Compartir diagnóstico")) }
                .setNegativeButton("Borrar historial") { _, _ ->
                    AlertDialog.Builder(this@MainActivity).setTitle("Borrar historial TFT")
                        .setMessage("Se borrarán los fallos y recuperaciones guardados en este dispositivo.")
                        .setNegativeButton("Cancelar", null).setPositiveButton("Borrar") { _, _ ->
                            scope.launch {
                                val cleared = withContext(Dispatchers.IO) { MapDiagnosticHistory(applicationContext).clear() }
                                Toast.makeText(this@MainActivity, if (cleared) "Historial borrado" else "No se pudo borrar el historial", Toast.LENGTH_SHORT).show()
                            }
                        }.show()
                }.show()
        }
    }
    private fun showLicenses() {
        val files = arrayOf("PILLION_LICENSE.md", "MAPLIBRE_LICENSE.md", "GSON_LICENSE.md", "OFFLINE_FONT_LICENSE.md", "OFFLINE_DATA_LICENSE.md")
        AlertDialog.Builder(this).setTitle("Licencias").setItems(arrayOf("Pillion", "MapLibre", "Gson", "Noto Sans · SIL OFL", "Datos Asturias · ODbL")) { _, which ->
            val text = assets.open(files[which]).bufferedReader().use { it.readText() }
            AlertDialog.Builder(this).setTitle(files[which]).setMessage(text).setPositiveButton("Cerrar", null).setNeutralButton("Créditos OSM") { _, _ -> openUrl("https://www.openstreetmap.org/copyright") }.show()
        }.show()
    }
    private fun showOfflineMaps() {
        offlineDialog?.dismiss()
        val box = ui.body()
        box.addView(ui.caption("Mapas y lugares sin conexión. Las rutas y la búsqueda de direcciones siguen necesitando Internet.", 13f))
        box.addView(ui.sectionHeader("Añadir mapas"))
        box.addView(ui.settingRow("Descargar regiones", "Catálogo por país") { showRegionalCatalog() })
        box.addView(ui.divider())
        box.addView(ui.settingRow("Importar región", "Archivo .navframe nuevo o actualizado") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 74) })
        box.addView(ui.divider())
        box.addView(ui.settingRow("Instalar Asturias incluido") { importOffline { offlineManager.installBundledAsturias() } })
        box.addView(ui.divider())
        box.addView(ui.settingRow("Importar PMTiles NavFrame") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 73) })
        box.addView(ui.divider())
        box.addView(ui.settingRow("Usar mapa online", "Predeterminado, necesita Internet", value = null) { selectMapSource(TileSource("asset://map/tft-style.json", ConfiguredMapDataSource.DEFAULT_ATTRIBUTION)) })
        val installProgress = ui.caption("", 13f)
        box.addView(ui.row().apply {
            addView(installProgress, LinearLayout.LayoutParams(0, -2, 1f))
            addView(ui.textButton("Cancelar importación") { offlineTask?.cancel(); hint.text = "Importación cancelada" })
        })
        box.addView(ui.sectionHeader("Instalados"))
        val regionalPacks = ui.column(); box.addView(regionalPacks)
        val packs = ui.column(); box.addView(packs)
        box.addView(ui.caption("Límite total: 1 GiB. Las versiones anteriores de una región se conservan."))
        val dialog = ui.dialog("Mapas offline", box)
        offlineDialog = dialog
        fun installedRow(title: String, subtitle: String, use: (() -> Unit)?, delete: (() -> Unit)?): View = ui.column().apply {
            addView(ui.settingRow(title, subtitle, value = null) { }.apply { isClickable = false })
            addView(ui.row().apply {
                use?.let { addView(ui.textButton("Usar") { it() }.apply { contentDescription = "Usar $title" }) }
                delete?.let { addView(ui.textButton("Borrar") { it() }.apply { contentDescription = "Borrar $title"; setTextColor(0xFFFF9C9C.toInt()) }) }
            })
            addView(ui.divider())
        }
        val collector = scope.launch {
            offlineManager.packs.collect { regions ->
                packs.removeAllViews()
                regions.forEach { pack ->
                    val size = "%.1f MiB".format(java.util.Locale.ROOT, pack.completedBytes / 1048576.0)
                    val ready = pack.state == OfflinePackState.READY
                    packs.addView(installedRow(pack.name, "$size · ${if (ready) "listo" else "copiando…"}", if (ready) ({ selectMapSource(pack.source); Unit }) else null, if (!ready) null else ({
                            scope.launch {
                                try {
                                    if (service?.mapSource()?.uri == pack.source.uri) {
                                        check(selectMapSource(TileSource("asset://map/tft-style.json", ConfiguredMapDataSource.DEFAULT_ATTRIBUTION)))
                                        rebuildPhoneMap() // Release native readers before removing an active private archive.
                                    }
                                    service?.releaseMapFallback()
                                    offlineManager.delete(pack.id)
                                    hint.text = "Paquete offline borrado"
                                } catch (_: Exception) { hint.text = "No se pudo borrar el paquete" }
                            }
                        })))
                }
            }
        }
        val regionalCollector = scope.launch {
            regionalManager.regions.collect { regions ->
                regionalPacks.removeAllViews()
                regions.forEach { region ->
                    val title = "${region.manifest.name} ${region.manifest.version}"
                    regionalPacks.addView(installedRow(title, "%.1f MiB · datos OSM ${region.manifest.osmTimestamp.take(10)} · mapa y lugares".format(java.util.Locale.ROOT, region.bytes / 1048576.0), { selectMapSource(region.source); Unit }, {
                        scope.launch {
                            try {
                                if (service?.mapSource()?.uri == region.source.uri) {
                                    check(selectMapSource(TileSource("asset://map/tft-style.json", ConfiguredMapDataSource.DEFAULT_ATTRIBUTION)))
                                    rebuildPhoneMap()
                                }
                                service?.releaseMapFallback()
                                regionalManager.delete(region.folderId)
                                displayedPlaces = emptyList(); phoneMap?.setPlaces(emptyList())
                                hint.text = "Región borrada"
                            } catch (_: Exception) { hint.text = "No se pudo borrar la región" }
                        }
                    }))
                }
            }
        }
        val progressCollector = scope.launch {
            regionalManager.progress.collect { value -> installProgress.text = value?.let { "${it.stage} · ${it.completed / 1048576} MiB${it.total?.let { total -> " / ${total / 1048576} MiB" } ?: ""}" } ?: "" }
        }
        dialog.setOnDismissListener { regionalCollector.cancel(); progressCollector.cancel(); collector.cancel(); if (offlineDialog === dialog) offlineDialog = null }
        dialog.show()
        scope.launch { offlineManager.refresh(); regionalManager.refresh() }
    }
    private fun showRegionalCatalog() {
        val address = getSharedPreferences("regional_downloads", MODE_PRIVATE).getString("url", DEFAULT_REGIONAL_CATALOG).orEmpty()
        val box = ui.body()
        val query = ui.input("Buscar país o región")
        box.addView(query)
        val status = ui.caption("Cargando catálogo…", 13f); box.addView(status)
        val rows = ui.column(); box.addView(rows)
        val progress = ui.caption("", 13f); box.addView(progress)
        box.addView(ui.textButton("Cancelar descarga") { offlineTask?.cancel() })
        box.addView(ui.caption("Mantén NavFrame abierto durante la descarga. El archivo se comprueba antes de instalarlo."))
        val dialog = ui.dialog("Regiones del mundo", box)
        var entries = emptyList<RegionalCatalogEntry>()
        fun render() {
            rows.removeAllViews()
            val search = query.text.toString().trim()
            val filtered = entries.filter { "${it.manifest.name} ${it.country.orEmpty()} ${it.countryCode.orEmpty()} ${it.region.orEmpty()}".contains(search, ignoreCase = true) }
            status.text = if (entries.isEmpty()) "No hay regiones publicadas" else "${filtered.size} de ${entries.size} regiones"
            filtered.take(100).forEachIndexed { index, item ->
                val m = item.manifest
                val size = "%.1f MiB".format(java.util.Locale.ROOT, item.archive.bytes / 1048576.0)
                val cameras = item.cameraCount?.let { " · $it radares OSM" }.orEmpty()
                if (index > 0) rows.addView(ui.divider())
                rows.addView(ui.settingRow(m.name, listOf(item.country.orEmpty().ifEmpty { null }, size).filterNotNull().joinToString(" · ") + cameras + " · datos OSM ${m.osmTimestamp.take(10)}", value = "Instalar", description = "Instalar ${m.name}") {
                    if (offlineTask?.isActive == true) { hint.text = "Espera o cancela la instalación actual"; return@settingRow }
                    offlineTask = scope.launch {
                        try {
                            val installed = regionalDownloads.install(address, item)
                            selectMapSource(installed.source)
                            phoneMap?.refreshPlaces()
                            status.text = "${m.name} instalado"
                        } catch (cancelled: CancellationException) { status.text = "Descarga cancelada"; throw cancelled }
                        catch (_: Exception) { status.text = "No se pudo instalar: revisa conexión, espacio y catálogo" }
                    }
                })
            }
            if (filtered.size > 100) rows.addView(ui.caption("Afina la búsqueda para ver más regiones", 13f))
        }
        query.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        val loading = scope.launch {
            try {
                require(address.isNotBlank())
                entries = regionalDownloads.fetchCatalog(address).regions.sortedWith(compareBy({ it.country.orEmpty() }, { it.manifest.name }))
                render()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { status.text = "Catálogo no disponible. Comprueba tu conexión e inténtalo de nuevo." }
        }
        val observing = scope.launch { regionalManager.progress.collect { p -> progress.text = p?.let { "${it.stage} · ${it.completed / 1048576} / ${(it.total ?: 0) / 1048576} MiB" }.orEmpty() } }
        dialog.setOnDismissListener { loading.cancel(); observing.cancel() }
        dialog.show()
    }

    private fun selectMapSource(source: TileSource): Boolean {
        try {
            val current = service ?: return false
            current.saveMapSource(if (source.uri.startsWith("asset://")) "" else source.uri, source.attribution)
            phoneMap?.loadStyle(current.mapSource()); phoneMap?.refreshPlaces(); credits.text = compactAttribution(current.mapSource().attribution)
            hint.text = if (source.uri.startsWith("file://")) "Mapa offline activo · búsqueda y rutas necesitan Internet" else "Mapa online activo"
            return true
        } catch (_: Exception) { hint.text = "No se pudo activar la fuente de mapa"; return false }
    }
    private fun rebuildPhoneMap() {
        phoneMap?.let { old -> if (uiResumed) old.onPause(); if (uiStarted) old.onStop(); old.onDestroy() }
        mapHost.removeAllViews()
        phoneMap = createPhoneMap(null)?.also {
            mapHost.addView(it.view, FrameLayout.LayoutParams(-1, -1))
            it.setPlaces(displayedPlaces)
            if (uiStarted) it.onStart(); if (uiResumed) it.onResume()
            service?.let { current -> it.loadStyle(current.mapSource()); it.update(current.navigationState.value) }
        }
    }
    private fun importOffline(action: suspend () -> OfflineMapPack) {
        if (offlineTask?.isActive == true) { hint.text = "Ya hay una importación en curso"; return }
        offlineTask = scope.launch {
            try { val pack = action(); hint.text = "${pack.name} listo · pulsa Usar en Mapas offline" }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { hint.text = error.message?.takeIf { error is IllegalArgumentException } ?: "No se pudo importar el mapa offline" }
        }
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode !in listOf(73, 74, 76) || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == 76) {
            if (service == null) pendingImportUri = uri else importRoute(uri)
            return
        }
        showOfflineMaps()
        if (requestCode == 74) {
            if (offlineTask?.isActive == true) { hint.text = "Ya hay una importación en curso"; return }
            offlineTask = scope.launch {
                try {
                    val input = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("No se pudo abrir el archivo")
                    val region = regionalManager.importPackage(input)
                    hint.text = "${region.manifest.name} ${region.manifest.version} listo · pulsa Usar en Mapas offline"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { hint.text = error.message?.takeIf { error is IllegalArgumentException } ?: "No se pudo importar la región" }
            }
            return
        }
        importOffline {
            val input = contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("No se pudo abrir el archivo")
            offlineManager.importArchive(input, "Paquete importado")
        }
    }
    private fun openAppSettings() { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
    private fun openUrl(url: String) { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun label(value: String, size: Float) = TextView(this).apply { text = value; textSize = size; setTextColor(Color.WHITE); setPadding(0, dp(3), 0, dp(3)) }
    private fun edit(value: String) = EditText(this).apply { hint = value; setSingleLine(true); setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY) }
    private fun rounded(color: Int, radius: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun button(title: String, action: () -> Unit) = Button(this).apply {
        text = title; textSize = if (title.length == 1) 22f else 13f; isAllCaps = false; minHeight = dp(48); setTextColor(Color.WHITE)
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), rounded(0xFF31413F.toInt(), 16))
            addState(intArrayOf(android.R.attr.state_pressed), rounded(0xFF365A56.toInt(), 16))
            addState(intArrayOf(), rounded(0xEE24333F.toInt(), 16))
        }
        setPadding(dp(12), dp(8), dp(12), dp(8)); setOnClickListener { action() }
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}

/** Fuel list radius; widened once when fewer than three stations are found. */
private const val NEAR_FUEL_RADIUS_METERS = 10_000.0
private const val WIDE_FUEL_RADIUS_METERS = 25_000.0
