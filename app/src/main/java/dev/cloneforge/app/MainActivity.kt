package dev.cloneforge.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import dev.cloneforge.patcher.installer.DeviceOwnerSupport
import dev.cloneforge.patcher.installer.RootHelper
import dev.cloneforge.patcher.installer.ShizukuInstaller
import rikka.shizuku.Shizuku
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Modern Material 3 Main Activity featuring:
 *  - Bottom Navigation Bar with 3 tabs: Apps, Clones, Settings
 *  - Multi-selection, Select All / Deselect All, and automated batch actions on both lists
 *  - Unlimited cloning with quick chips and number steppers
 *  - Per-instance launcher icon hue shifting and badge overlay
 *  - Silent root installation option using Magisk su
 *  - Silent Shizuku / ADB shell installation option (no root required)
 *  - Comprehensive app preferences and cache cleaning
 */
class MainActivity : AppCompatActivity() {

    private data class PendingCloneRequest(
        val app: AppItem?,
        val targetPackages: List<String>,
        val labelPrefix: String?,
        val cloneCount: Int,
        val addNumberName: Boolean,
        val addNumberIcon: Boolean,
        val hueEnabled: Boolean,
        val rootInstall: Boolean,
        val shizukuInstall: Boolean,
        val silent: Boolean
    )

    private val history by lazy { CloneHistoryStore(this) }
    private val prefs by lazy { PreferencesManager(this) }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var bottomNav: BottomNavigationView

    // Tab Views
    private lateinit var tabAppsView: View
    private lateinit var tabClonesView: View
    private lateinit var tabToolsView: View
    private lateinit var tabSettingsView: View

    // Tab 1: Apps views
    private lateinit var appAdapter: AppAdapter
    private lateinit var searchInput: TextInputEditText
    private lateinit var includeSystemSwitch: MaterialSwitch
    private lateinit var appRecycler: RecyclerView
    private lateinit var appEmptyView: TextView
    private lateinit var appLoadingView: ProgressBar
    private lateinit var appCountBadge: TextView
    private lateinit var frequentAppsStrip: LinearLayout
    private lateinit var tvDeviceUsername: TextView
    private lateinit var ivDeviceIdentity: ImageView
    private lateinit var btnAppsSelectMode: MaterialButton
    private lateinit var cardAppsSelectionBar: View
    private lateinit var btnAppsSelectionClose: View
    private lateinit var tvAppsSelectionCount: TextView
    private lateinit var btnAppsSelectAll: MaterialButton
    private lateinit var btnAppsBatchClone: MaterialButton

    // Tab 2: Clones views
    private lateinit var cloneAdapter: CloneAdapter
    private lateinit var cloneRecycler: RecyclerView
    private lateinit var cloneEmptyView: View
    private lateinit var cloneCountBadge: TextView
    private lateinit var btnEmptyBrowseApps: MaterialButton
    private lateinit var btnClonesSelectMode: MaterialButton
    private lateinit var cardClonesSelectionBar: View
    private lateinit var btnClonesSelectionClose: View
    private lateinit var tvClonesSelectionCount: TextView
    private lateinit var btnClonesSelectAll: MaterialButton
    private lateinit var btnClonesBatchInstall: MaterialButton
    private lateinit var btnClonesBatchUninstall: MaterialButton
    private lateinit var btnClonesBatchRemove: MaterialButton

    // Tab 3: Settings views
    private lateinit var rowTheme: View
    private lateinit var tvThemeSummary: TextView
    private lateinit var switchPrefHue: MaterialSwitch
    private lateinit var switchPrefBadge: MaterialSwitch
    private lateinit var switchPrefShizuku: MaterialSwitch
    private lateinit var rowShizukuStatus: View
    private lateinit var ivShizukuStatusIcon: ImageView
    private lateinit var tvShizukuStatus: TextView
    private lateinit var switchPrefRoot: MaterialSwitch
    private lateinit var ivRootStatusIcon: ImageView
    private lateinit var tvRootStatus: TextView
    private lateinit var rowDeviceOwnerStatus: View
    private lateinit var tvDeviceOwnerStatus: TextView
    private lateinit var rowClearCache: View
    private lateinit var tvCacheSummary: TextView
    private lateinit var rowSettingProxy: View
    private lateinit var tvProxySummary: TextView
    private lateinit var rowSettingAndroidId: View
    private lateinit var tvAndroidIdSummary: TextView
    private lateinit var tvAboutVersion: TextView
    private lateinit var btnToolBatch: MaterialButton
    private lateinit var btnToolManage: MaterialButton
    private lateinit var btnToolCleanup: MaterialButton

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == 1001) {
            runOnUiThread {
                updateSettingsUi()
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "Shizuku authorization granted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Shizuku authorization denied", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private var allApps: List<AppItem> = emptyList()
    private var pendingRequest: PendingCloneRequest? = null

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            pendingRequest?.let { request ->
                pendingRequest = null
                startCloneService(request)
            }
        }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { updateSettingsUi() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { updateSettingsUi() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs.applyTheme()
        setContentView(R.layout.activity_main)

        initViews()
        setupBottomNav()
        setupAppsTab()
        setupClonesTab()
        setupSettingsTab()
        setupToolsTab()
        setupBackPressHandler()

        loadInstalledApps()
        collectCloneBus()
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
        Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
    }

    private fun setupBackPressHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (appAdapter.isSelectionMode) {
                    exitAppsSelectionMode()
                    return
                }
                if (cloneAdapter.isSelectionMode) {
                    exitClonesSelectionMode()
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun initViews() {
        toolbar = findViewById(R.id.toolbar_main)
        bottomNav = findViewById(R.id.bottom_navigation)

        tabAppsView = findViewById(R.id.tab_apps_view)
        tabClonesView = findViewById(R.id.tab_clones_view)
        tabToolsView = findViewById(R.id.tab_tools_view)
        tabSettingsView = findViewById(R.id.tab_settings_view)

        // Apps tab views
        searchInput = tabAppsView.findViewById(R.id.input_search)
        includeSystemSwitch = tabAppsView.findViewById(R.id.switch_include_system)
        appRecycler = tabAppsView.findViewById(R.id.recycler_apps)
        appEmptyView = tabAppsView.findViewById(R.id.tv_empty_list)
        appLoadingView = tabAppsView.findViewById(R.id.progress_loading)
        appCountBadge = tabAppsView.findViewById(R.id.tv_app_count_badge)
        frequentAppsStrip = tabAppsView.findViewById(R.id.strip_frequent_clones)
        tvDeviceUsername = tabAppsView.findViewById(R.id.tv_device_username)
        ivDeviceIdentity = tabAppsView.findViewById(R.id.iv_device_identity)
        btnAppsSelectMode = tabAppsView.findViewById(R.id.btn_apps_select_mode)
        cardAppsSelectionBar = tabAppsView.findViewById(R.id.card_apps_selection_bar)
        btnAppsSelectionClose = tabAppsView.findViewById(R.id.btn_apps_selection_close)
        tvAppsSelectionCount = tabAppsView.findViewById(R.id.tv_apps_selection_count)
        btnAppsSelectAll = tabAppsView.findViewById(R.id.btn_apps_select_all)
        btnAppsBatchClone = tabAppsView.findViewById(R.id.btn_apps_batch_clone)

        // Clones tab views
        cloneRecycler = tabClonesView.findViewById(R.id.recycler_clones)
        cloneEmptyView = tabClonesView.findViewById(R.id.ll_clones_empty)
        cloneCountBadge = tabClonesView.findViewById(R.id.tv_clones_count_badge)
        btnEmptyBrowseApps = tabClonesView.findViewById(R.id.btn_empty_browse_apps)
        btnClonesSelectMode = tabClonesView.findViewById(R.id.btn_clones_select_mode)
        cardClonesSelectionBar = tabClonesView.findViewById(R.id.card_clones_selection_bar)
        btnClonesSelectionClose = tabClonesView.findViewById(R.id.btn_clones_selection_close)
        tvClonesSelectionCount = tabClonesView.findViewById(R.id.tv_clones_selection_count)
        btnClonesSelectAll = tabClonesView.findViewById(R.id.btn_clones_select_all)
        btnClonesBatchInstall = tabClonesView.findViewById(R.id.btn_clones_batch_install)
        btnClonesBatchUninstall = tabClonesView.findViewById(R.id.btn_clones_batch_uninstall)
        btnClonesBatchRemove = tabClonesView.findViewById(R.id.btn_clones_batch_remove)

        // Settings tab views
        rowTheme = tabSettingsView.findViewById(R.id.row_setting_theme)
        tvThemeSummary = tabSettingsView.findViewById(R.id.tv_theme_summary)
        switchPrefHue = tabSettingsView.findViewById(R.id.switch_pref_hue)
        switchPrefBadge = tabSettingsView.findViewById(R.id.switch_pref_badge)
        switchPrefShizuku = tabSettingsView.findViewById(R.id.switch_pref_shizuku)
        rowShizukuStatus = tabSettingsView.findViewById(R.id.row_shizuku_status)
        ivShizukuStatusIcon = tabSettingsView.findViewById(R.id.iv_shizuku_status_icon)
        tvShizukuStatus = tabSettingsView.findViewById(R.id.tv_shizuku_status)
        switchPrefRoot = tabSettingsView.findViewById(R.id.switch_pref_root)
        ivRootStatusIcon = tabSettingsView.findViewById(R.id.iv_root_status_icon)
        tvRootStatus = tabSettingsView.findViewById(R.id.tv_root_status)
        rowDeviceOwnerStatus = tabSettingsView.findViewById(R.id.row_device_owner_status)
        tvDeviceOwnerStatus = tabSettingsView.findViewById(R.id.tv_device_owner_status)
        rowClearCache = tabSettingsView.findViewById(R.id.row_clear_cache)
        tvCacheSummary = tabSettingsView.findViewById(R.id.tv_cache_summary)
        rowSettingProxy = tabSettingsView.findViewById(R.id.row_setting_proxy)
        tvProxySummary = tabSettingsView.findViewById(R.id.tv_proxy_summary)
        rowSettingAndroidId = tabSettingsView.findViewById(R.id.row_setting_android_id)
        tvAndroidIdSummary = tabSettingsView.findViewById(R.id.tv_android_id_summary)
        tvAboutVersion = tabSettingsView.findViewById(R.id.tv_about_version)
        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull()
        if (!versionName.isNullOrBlank()) {
            tvAboutVersion.text = getString(R.string.about_version, versionName)
        }
    }

    private fun setupBottomNav() {
        toolbar.inflateMenu(R.menu.toolbar_home_actions)
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_active_clones -> {
                    bottomNav.selectedItemId = R.id.nav_clones
                    true
                }
                R.id.action_home_settings -> {
                    bottomNav.selectedItemId = R.id.nav_settings
                    true
                }
                else -> false
            }
        }
        toolbar.menu.findItem(R.id.action_active_clones)?.actionView?.setOnClickListener {
            bottomNav.selectedItemId = R.id.nav_clones
        }
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_apps -> {
                    switchTab(0)
                    true
                }
                R.id.nav_clones -> {
                    switchTab(1)
                    true
                }
                R.id.nav_tools -> {
                    switchTab(2)
                    true
                }
                R.id.nav_settings -> {
                    switchTab(3)
                    true
                }
                else -> false
            }
        }
    }

    private fun switchTab(tabIndex: Int) {
        if (tabIndex != 0 && appAdapter.isSelectionMode) exitAppsSelectionMode()
        if (tabIndex != 1 && cloneAdapter.isSelectionMode) exitClonesSelectionMode()

        tabAppsView.isVisible = tabIndex == 0
        tabClonesView.isVisible = tabIndex == 1
        tabToolsView.isVisible = tabIndex == 2
        tabSettingsView.isVisible = tabIndex == 3

        when (tabIndex) {
            0 -> toolbar.title = getString(R.string.app_title)
            1 -> {
                toolbar.title = getString(R.string.title_your_clones)
                renderClones()
            }
            2 -> toolbar.title = getString(R.string.nav_tools)
            3 -> {
                toolbar.title = getString(R.string.title_settings)
                updateSettingsUi()
            }
        }
    }

    private fun setupToolsTab() {
        btnToolBatch = tabToolsView.findViewById(R.id.btn_tool_batch)
        btnToolManage = tabToolsView.findViewById(R.id.btn_tool_manage)
        btnToolCleanup = tabToolsView.findViewById(R.id.btn_tool_cleanup)

        btnToolBatch.setOnClickListener {
            bottomNav.selectedItemId = R.id.nav_apps
            btnAppsSelectMode.post {
                if (!appAdapter.isSelectionMode) btnAppsSelectMode.performClick()
            }
        }
        btnToolManage.setOnClickListener {
            bottomNav.selectedItemId = R.id.nav_clones
        }
        btnToolCleanup.setOnClickListener {
            bottomNav.selectedItemId = R.id.nav_settings
            rowClearCache.performClick()
        }
    }

    private fun setupAppsTab() {
        tvDeviceUsername.text = prefs.deviceUsername
        updateDeviceAvatar()
        tabAppsView.findViewById<View>(R.id.card_home_profiles)
            .setOnClickListener { bottomNav.selectedItemId = R.id.nav_clones }
        tabAppsView.findViewById<MaterialButton>(R.id.btn_roll_device_identity)
            .setOnClickListener {
                tvDeviceUsername.text = prefs.rollDeviceUsername()
                prefs.deviceAvatar = (prefs.deviceAvatar + 1) % 4
                updateDeviceAvatar()
            }
        appAdapter = AppAdapter(
            onClick = ::showCloneSheet,
            onSelectionChanged = ::onAppsSelectionChanged
        )
        appRecycler.layoutManager = LinearLayoutManager(this)
        appRecycler.adapter = appAdapter

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        includeSystemSwitch.setOnCheckedChangeListener { _, _ -> applyFilter() }

        btnAppsSelectMode.setOnClickListener {
            appAdapter.setSelectionMode(true)
        }

        btnAppsSelectionClose.setOnClickListener {
            exitAppsSelectionMode()
        }

        btnAppsSelectAll.setOnClickListener {
            if (appAdapter.selectedPackages.size == appAdapter.itemCount && appAdapter.itemCount > 0) {
                appAdapter.deselectAll()
            } else {
                appAdapter.selectAll()
            }
        }

        btnAppsBatchClone.setOnClickListener {
            val selected = appAdapter.getSelectedItems()
            if (selected.isNotEmpty()) {
                showBatchCloneSheet(selected)
            }
        }
    }

    private fun updateDeviceAvatar() {
        val avatars = intArrayOf(
            R.drawable.ic_identity_ghost,
            R.drawable.ic_identity_nova,
            R.drawable.ic_identity_orbit,
            R.drawable.ic_identity_raven
        )
        ivDeviceIdentity.setImageResource(avatars[prefs.deviceAvatar])
    }

    private fun onAppsSelectionChanged(count: Int) {
        if (appAdapter.isSelectionMode) {
            cardAppsSelectionBar.isVisible = true
            btnAppsSelectMode.isVisible = false
            tvAppsSelectionCount.text = getString(R.string.selected_count_format, count)
            btnAppsBatchClone.isEnabled = count > 0
            btnAppsBatchClone.text = if (count > 0) "Clone ($count)" else "Clone"
            val total = appAdapter.itemCount
            btnAppsSelectAll.text = if (count == total && total > 0) {
                getString(R.string.action_deselect_all)
            } else {
                getString(R.string.action_select_all)
            }
        } else {
            cardAppsSelectionBar.isVisible = false
            btnAppsSelectMode.isVisible = true
        }
    }

    private fun exitAppsSelectionMode() {
        appAdapter.setSelectionMode(false)
        cardAppsSelectionBar.isVisible = false
        btnAppsSelectMode.isVisible = true
    }

    private fun setupClonesTab() {
        cloneAdapter = CloneAdapter(
            onOpenClick = ::openClone,
            onInstallClick = ::installCloneApk,
            onUninstallClick = ::confirmUninstall,
            onIdentityClick = ::showIdentityDialog,
            onRenameClick = ::renameClone,
            onSelectionChanged = ::onClonesSelectionChanged
        )
        cloneRecycler.layoutManager = LinearLayoutManager(this)
        cloneRecycler.adapter = cloneAdapter

        btnEmptyBrowseApps.setOnClickListener {
            bottomNav.selectedItemId = R.id.nav_apps
        }

        btnClonesSelectMode.setOnClickListener {
            cloneAdapter.setSelectionMode(true)
        }

        btnClonesSelectionClose.setOnClickListener {
            exitClonesSelectionMode()
        }

        btnClonesSelectAll.setOnClickListener {
            if (cloneAdapter.selectedClonePackages.size == cloneAdapter.itemCount && cloneAdapter.itemCount > 0) {
                cloneAdapter.deselectAll()
            } else {
                cloneAdapter.selectAll()
            }
        }

        btnClonesBatchInstall.setOnClickListener {
            batchInstallSelectedClones()
        }

        btnClonesBatchUninstall.setOnClickListener {
            batchUninstallSelectedClones()
        }

        btnClonesBatchRemove.setOnClickListener {
            batchRemoveSelectedClones()
        }
    }

    private fun onClonesSelectionChanged(count: Int) {
        if (cloneAdapter.isSelectionMode) {
            cardClonesSelectionBar.isVisible = true
            btnClonesSelectMode.isVisible = false
            tvClonesSelectionCount.text = getString(R.string.selected_count_format, count)
            val total = cloneAdapter.itemCount
            btnClonesSelectAll.text = if (count == total && total > 0) {
                getString(R.string.action_deselect_all)
            } else {
                getString(R.string.action_select_all)
            }

            val selected = cloneAdapter.getSelectedItems()
            val countInstallable = selected.count { !it.isInstalled && it.entry.apkPath.isNotBlank() && File(it.entry.apkPath).exists() }
            val countInstalled = selected.count { it.isInstalled }

            btnClonesBatchInstall.isEnabled = countInstallable > 0
            btnClonesBatchInstall.text = if (countInstallable > 0) "Install ($countInstallable)" else "Install"

            btnClonesBatchUninstall.isEnabled = countInstalled > 0
            btnClonesBatchUninstall.text = if (countInstalled > 0) "Uninstall ($countInstalled)" else "Uninstall"

            btnClonesBatchRemove.isEnabled = count > 0
            btnClonesBatchRemove.text = if (count > 0) "Remove ($count)" else "Remove"
        } else {
            cardClonesSelectionBar.isVisible = false
            btnClonesSelectMode.isVisible = true
        }
    }

    private fun exitClonesSelectionMode() {
        cloneAdapter.setSelectionMode(false)
        cardClonesSelectionBar.isVisible = false
        btnClonesSelectMode.isVisible = true
    }

    private fun batchInstallSelectedClones() {
        val selected = cloneAdapter.getSelectedItems()
        val installable = selected.filter { !it.isInstalled && it.entry.apkPath.isNotBlank() && File(it.entry.apkPath).exists() }
        if (installable.isEmpty()) {
            Toast.makeText(this, "None of the selected clones have an installable APK", Toast.LENGTH_SHORT).show()
            return
        }

        exitClonesSelectionMode()
        for (item in installable) {
            installCloneApk(item.entry)
        }
    }

    private fun batchUninstallSelectedClones() {
        val selected = cloneAdapter.getSelectedItems()
        val installed = selected.filter { it.isInstalled }
        if (installed.isEmpty()) {
            Toast.makeText(this, "None of the selected clones are currently installed", Toast.LENGTH_SHORT).show()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_batch_uninstall_title)
            .setMessage(getString(R.string.confirm_batch_uninstall_msg, installed.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.button_uninstall) { _, _ ->
                val hasRoot = RootHelper.isRootAvailable()
                val hasShizuku = ShizukuInstaller.isShizukuPermissionGranted()
                if (prefs.isRootInstallEnabled && hasRoot) {
                    Toast.makeText(this, "Silently uninstalling ${installed.size} clones via root…", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        var successCount = 0
                        for (item in installed) {
                            val ok = RootHelper.uninstallPackage(item.entry.clonePackage)
                            if (ok) {
                                history.removeCloneAndArtifacts(item.entry.clonePackage)
                                successCount++
                            }
                        }
                        withContext(Dispatchers.Main) {
                            exitClonesSelectionMode()
                            renderClones()
                            Toast.makeText(this@MainActivity, "Uninstalled $successCount of ${installed.size} clones", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else if (prefs.isShizukuInstallEnabled && hasShizuku) {
                    Toast.makeText(this, "Silently uninstalling ${installed.size} clones via Shizuku…", Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch(Dispatchers.IO) {
                        var successCount = 0
                        for (item in installed) {
                            val ok = ShizukuInstaller.uninstallPackage(item.entry.clonePackage)
                            if (ok) {
                                history.removeCloneAndArtifacts(item.entry.clonePackage)
                                successCount++
                            }
                        }
                        withContext(Dispatchers.Main) {
                            exitClonesSelectionMode()
                            renderClones()
                            Toast.makeText(this@MainActivity, "Uninstalled $successCount of ${installed.size} clones via Shizuku", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    exitClonesSelectionMode()
                    for (item in installed) {
                        startSystemUninstaller(item.entry.clonePackage)
                    }
                }
            }
            .show()
    }

    private fun batchRemoveSelectedClones() {
        val selected = cloneAdapter.getSelectedItems()
        if (selected.isEmpty()) return

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_batch_remove_title)
            .setMessage(getString(R.string.confirm_batch_remove_msg, selected.size))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.button_uninstall) { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    for (item in selected) {
                        history.removeCloneAndArtifacts(item.entry.clonePackage)
                    }
                    withContext(Dispatchers.Main) {
                        exitClonesSelectionMode()
                        renderClones()
                        Toast.makeText(this@MainActivity, "Removed ${selected.size} clones from list", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun setupSettingsTab() {
        updateSettingsUi()

        rowTheme.setOnClickListener { showThemeDialog() }

        switchPrefHue.setOnCheckedChangeListener { _, isChecked ->
            prefs.isAutoHueEnabled = isChecked
        }
        switchPrefBadge.setOnCheckedChangeListener { _, isChecked ->
            prefs.isBadgeIconsEnabled = isChecked
        }
        switchPrefShizuku.setOnCheckedChangeListener { _, isChecked ->
            prefs.isShizukuInstallEnabled = isChecked
        }
        rowShizukuStatus.setOnClickListener {
            if (ShizukuInstaller.isShizukuAvailable() && !ShizukuInstaller.isShizukuPermissionGranted()) {
                ShizukuInstaller.requestPermission(1001)
            } else if (!ShizukuInstaller.isShizukuAvailable()) {
                // Shizuku is installed but its service is off; open the app so the
                // user can start it (wireless debugging or ADB).
                val launch = runCatching {
                    packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                }.getOrNull()
                if (launch != null) {
                    runCatching { startActivity(launch) }
                    Toast.makeText(this, R.string.shizuku_open_app_hint, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, R.string.shizuku_status_not_running, Toast.LENGTH_SHORT).show()
                }
            }
        }
        switchPrefRoot.setOnCheckedChangeListener { _, isChecked ->
            prefs.isRootInstallEnabled = isChecked
        }
        rowDeviceOwnerStatus.setOnClickListener { showDeviceOwnerDialog() }

        rowClearCache.setOnClickListener { clearStagingCache() }
        rowSettingProxy.setOnClickListener { showProxyDialog() }
        rowSettingAndroidId.setOnClickListener { showAndroidIdDialog() }
    }

    private fun updateSettingsUi() {
        tvThemeSummary.text = when (prefs.themeMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> getString(R.string.theme_light)
            AppCompatDelegate.MODE_NIGHT_YES -> getString(R.string.theme_dark)
            else -> getString(R.string.theme_system)
        }

        switchPrefHue.isChecked = prefs.isAutoHueEnabled
        switchPrefBadge.isChecked = prefs.isBadgeIconsEnabled

        val hasShizukuRunning = ShizukuInstaller.isShizukuAvailable()
        val hasShizukuGranted = ShizukuInstaller.isShizukuPermissionGranted()
        when {
            hasShizukuGranted -> {
                tvShizukuStatus.text = getString(R.string.shizuku_status_authorized)
                tvShizukuStatus.setTextColor(Color.parseColor("#4CAF50"))
                ivShizukuStatusIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#4CAF50"))
                switchPrefShizuku.isEnabled = true
                switchPrefShizuku.isChecked = prefs.isShizukuInstallEnabled
            }
            hasShizukuRunning -> {
                tvShizukuStatus.text = getString(R.string.shizuku_status_permission_needed)
                tvShizukuStatus.setTextColor(Color.parseColor("#FF9800"))
                ivShizukuStatusIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#FF9800"))
                switchPrefShizuku.isEnabled = false
                switchPrefShizuku.isChecked = false
            }
            else -> {
                tvShizukuStatus.text = getString(R.string.shizuku_status_not_running)
                tvShizukuStatus.setTextColor(Color.GRAY)
                ivShizukuStatusIcon.imageTintList = ColorStateList.valueOf(Color.GRAY)
                switchPrefShizuku.isEnabled = false
                switchPrefShizuku.isChecked = false
            }
        }

        switchPrefRoot.isChecked = prefs.isRootInstallEnabled

        val hasRoot = RootHelper.isRootAvailable()
        if (hasRoot) {
            tvRootStatus.text = getString(R.string.root_status_granted)
            tvRootStatus.setTextColor(Color.parseColor("#4CAF50"))
            ivRootStatusIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#4CAF50"))
            switchPrefRoot.isEnabled = true
        } else {
            tvRootStatus.text = getString(R.string.root_status_not_granted)
            tvRootStatus.setTextColor(Color.GRAY)
            ivRootStatusIcon.imageTintList = ColorStateList.valueOf(Color.GRAY)
            switchPrefRoot.isEnabled = false
            switchPrefRoot.isChecked = false
        }

        tvProxySummary.text = if (prefs.proxyHost.isNotBlank() && prefs.proxyPort > 0) {
            "${prefs.proxyHost}:${prefs.proxyPort}"
        } else {
            getString(R.string.proxy_off_summary)
        }
        tvAndroidIdSummary.text = prefs.customAndroidId.ifBlank {
            getString(R.string.android_id_per_clone)
        }

        if (DeviceOwnerSupport.isDeviceOwner(this)) {
            tvDeviceOwnerStatus.text = getString(R.string.pref_device_owner_active)
            tvDeviceOwnerStatus.setTextColor(Color.parseColor("#4CAF50"))
        } else {
            tvDeviceOwnerStatus.text = getString(R.string.pref_device_owner_inactive)
            tvDeviceOwnerStatus.setTextColor(Color.GRAY)
        }

        updateCacheSummary()
    }

    private fun showDeviceOwnerDialog() {
        val setup = DeviceOwnerSupport.setupCommand(packageName)
        val remove = DeviceOwnerSupport.removeCommand(packageName)
        val isOwner = DeviceOwnerSupport.isDeviceOwner(this)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.device_owner_dialog_title)
            .setMessage(
                if (isOwner) getString(R.string.device_owner_dialog_active)
                else getString(R.string.device_owner_dialog_inactive, setup, remove)
            )
            .setNegativeButton(android.R.string.ok, null)
            .apply {
                if (!isOwner) {
                    setNeutralButton(R.string.device_owner_copy) { _, _ ->
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("CloniX Device Owner", setup))
                        Toast.makeText(this@MainActivity, R.string.device_owner_copied, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun showProxyDialog() {
        val density = resources.displayMetrics.density
        val pad = (22 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * density).toInt(), pad, 0)
        }
        val hostInput = EditText(this).apply {
            hint = "Proxy host (for example 192.168.1.10)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setText(prefs.proxyHost)
        }
        val portInput = EditText(this).apply {
            hint = "Port (for example 8080)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            if (prefs.proxyPort > 0) setText(prefs.proxyPort.toString())
        }
        val userInput = EditText(this).apply {
            hint = "Username (optional)"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setText(prefs.proxyUser)
        }
        val passInput = EditText(this).apply {
            hint = "Password (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setText(prefs.proxyPassword)
        }
        container.addView(hostInput)
        container.addView(portInput)
        container.addView(userInput)
        container.addView(passInput)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_proxy)
            .setMessage("New clones use this proxy for HTTP and HTTPS traffic. Existing clones keep their old settings.")
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("Turn off") { _, _ ->
                prefs.proxyHost = ""
                prefs.proxyPort = 0
                prefs.proxyUser = ""
                prefs.proxyPassword = ""
                updateSettingsUi()
                Toast.makeText(this, "Proxy turned off for new clones", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Save") { _, _ ->
                val host = hostInput.text.toString().trim()
                val port = portInput.text.toString().trim().toIntOrNull() ?: 0
                if (host.isEmpty() || port !in 1..65535) {
                    Toast.makeText(this, "Enter a proxy host and a port from 1 to 65535", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                prefs.proxyHost = host
                prefs.proxyPort = port
                prefs.proxyUser = userInput.text.toString()
                prefs.proxyPassword = passInput.text.toString()
                updateSettingsUi()
                Toast.makeText(this, "Proxy saved for new clones", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showAndroidIdDialog() {
        val density = resources.displayMetrics.density
        val pad = (22 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * density).toInt(), pad, 0)
        }
        val idInput = EditText(this).apply {
            hint = "16 characters: 0-9 and a-f"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(16))
            setText(prefs.customAndroidId)
        }
        val genBtn = Button(this).apply {
            text = "Generate random ID"
            setOnClickListener {
                val chars = "0123456789abcdef"
                val rnd = java.security.SecureRandom()
                idInput.setText((1..16).map { chars[rnd.nextInt(chars.length)] }.joinToString(""))
            }
        }
        container.addView(idInput)
        container.addView(genBtn)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_android_id)
            .setMessage("Pick the Android ID that new clones report. Existing clones keep their old ID.")
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("Different for each") { _, _ ->
                prefs.customAndroidId = ""
                updateSettingsUi()
                Toast.makeText(this, "Each new clone gets a different Android ID", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("Save") { _, _ ->
                val id = idInput.text.toString().trim().lowercase()
                if (!Regex("^[0-9a-f]{16}$").matches(id)) {
                    Toast.makeText(this, "Android ID must be 16 characters: 0-9 and a-f", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                prefs.customAndroidId = id
                updateSettingsUi()
                Toast.makeText(this, "Android ID saved for new clones", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showThemeDialog() {
        val themes = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val currentIdx = when (prefs.themeMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> 1
            AppCompatDelegate.MODE_NIGHT_YES -> 2
            else -> 0
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.pref_theme)
            .setSingleChoiceItems(themes, currentIdx) { dialog, which ->
                prefs.themeMode = when (which) {
                    1 -> AppCompatDelegate.MODE_NIGHT_NO
                    2 -> AppCompatDelegate.MODE_NIGHT_YES
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
                tvThemeSummary.text = themes[which]
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateCacheSummary() {
        lifecycleScope.launch(Dispatchers.IO) {
            val stagingDir = File(filesDir, "cloneforge/staging")
            val cacheDir = cacheDir
            val sizeBytes = (stagingDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }) +
                    (cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() })
            val mb = sizeBytes / (1024.0 * 1024.0)
            val text = String.format("%.2f MB cached", mb)
            withContext(Dispatchers.Main) {
                tvCacheSummary.text = text
            }
        }
    }

    private fun clearStagingCache() {
        lifecycleScope.launch(Dispatchers.IO) {
            val stagingDir = File(filesDir, "cloneforge/staging")
            val beforeBytes = (stagingDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }) +
                    (cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() })

            stagingDir.deleteRecursively()
            cacheDir.deleteRecursively()

            val mbFreed = beforeBytes / (1024.0 * 1024.0)
            withContext(Dispatchers.Main) {
                updateCacheSummary()
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.toast_cache_cleared, String.format("%.2f MB", mbFreed)),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun collectCloneBus() {
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloneBus.events.collect { event ->
                    if (event.finished) {
                        renderClones()
                    }
                }
            }
        }
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloneBus.uninstallConfirms.collect { event ->
                    val dialog = android.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Delete old clone?")
                        .setMessage("An old clone (${event.clonePackage}) uses a different signing key.\n\nDelete it and retry the install? All data of that clone will be lost.")
                        .setPositiveButton("Delete and retry") { _, _ ->
                            event.deferred.complete(true)
                        }
                        .setNegativeButton("Skip") { _, _ ->
                            event.deferred.complete(false)
                        }
                        .setOnCancelListener { event.deferred.complete(false) }
                        .create()
                    dialog.show()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderClones()
        updateSettingsUi()
        val request = pendingRequest
        if (request != null && (request.rootInstall || request.shizukuInstall ||
                packageManager.canRequestPackageInstalls())) {
            pendingRequest = null
            requestNotificationThenStart(request)
        } else if (request != null && !packageManager.canRequestPackageInstalls()) {
            pendingRequest = null
            Snackbar.make(appRecycler, R.string.install_permission_rationale, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun loadInstalledApps() {
        appLoadingView.isVisible = true
        appEmptyView.isVisible = false
        lifecycleScope.launch {
            allApps = fetchInstalledApps()
            appLoadingView.isVisible = false
            applyFilter()
            renderFrequentApps()
        }
    }

    private suspend fun fetchInstalledApps(): List<AppItem> = withContext(Dispatchers.IO) {
        val pm = packageManager
        try {
            pm.getInstalledPackages(PackageManager.GET_META_DATA)
                .asSequence()
                .mapNotNull { info ->
                    val ai = info.applicationInfo ?: return@mapNotNull null
                    val launch = pm.getLaunchIntentForPackage(info.packageName)
                    if (launch == null) return@mapNotNull null
                    AppItem(
                        label = ai.loadLabel(pm).toString(),
                        packageName = info.packageName,
                        icon = ai.loadIcon(pm),
                        isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    )
                }
                                    .filter { !isSelf(it.packageName) && !isClonePackage(it.packageName) }
                .sortedBy { it.label.lowercase() }
                .toList()
        } catch (t: Throwable) {
            Log.w(TAG, "package scan failed", t)
            emptyList()
        }
    }

    private fun isSelf(packageName: String): Boolean = packageName == this.packageName

    private fun isClonePackage(packageName: String): Boolean =
        CLONE_PACKAGE_REGEX.matches(packageName)

    private val CLONE_PACKAGE_REGEX = Regex(".*\\.cf\\d{3}$")

    private fun applyFilter() {
        if (!this::appAdapter.isInitialized) return
        val query = searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val includeSystem = includeSystemSwitch.isChecked
        val filtered = allApps.filter { app ->
            (!app.isSystem || includeSystem) &&
                    (query.isEmpty() ||
                            app.label.lowercase().contains(query) ||
                            app.packageName.lowercase().contains(query))
        }
        appAdapter.submitList(filtered)
        appEmptyView.isVisible = filtered.isEmpty()
        appRecycler.isVisible = filtered.isNotEmpty()
        appCountBadge.text = "${filtered.size} apps"
    }

    private fun renderClones() {
        val pm = packageManager
        val items = history.clones().map { entry ->
            val installed = try {
                pm.getPackageInfo(entry.clonePackage, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
            CloneItem(entry, installed)
        }
        cloneAdapter.submitList(items)
        cloneEmptyView.isVisible = items.isEmpty()
        cloneRecycler.isVisible = items.isNotEmpty()
        val installedCount = runCatching {
            packageManager.getInstalledPackages(0).count { isClonePackage(it.packageName) }
        }.getOrDefault(items.count { it.isInstalled })
        cloneCountBadge.text = "$installedCount installed"
        toolbar.menu.findItem(R.id.action_active_clones)?.actionView
            ?.findViewById<MaterialButton>(R.id.btn_active_clone_count)
            ?.text = getString(R.string.header_clone_count, installedCount)
        renderFrequentApps()
    }

    private fun renderFrequentApps() {
        if (!this::frequentAppsStrip.isInitialized) return
        frequentAppsStrip.removeAllViews()
        val installedAppsByPackage = allApps.associateBy { it.packageName }
        val historyCounts = history.clones().groupingBy { it.originalPackage }.eachCount()
        val installedCounts = runCatching {
            packageManager.getInstalledPackages(0)
                .asSequence()
                .mapNotNull { info ->
                    val clonePackage = info.packageName
                    if (!isClonePackage(clonePackage)) null
                    else clonePackage.replace(Regex("\\.cf\\d{3}$"), "")
                }
                .groupingBy { it }
                .eachCount()
        }.getOrDefault(emptyMap())
        val frequent = allApps.mapNotNull { app ->
            val count = maxOf(historyCounts[app.packageName] ?: 0, installedCounts[app.packageName] ?: 0)
            if (count == 0) null else app to count
        }.sortedWith(compareByDescending<Pair<AppItem, Int>> { it.second }
            .thenBy { it.first.label.lowercase() })
            .take(7)

        if (frequent.isEmpty()) {
            val empty = TextView(this).apply {
                text = getString(R.string.frequent_clones_empty)
                alpha = 0.65f
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), 0, dp(8), 0)
            }
            frequentAppsStrip.addView(
                empty,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(52))
            )
            return
        }

        for ((app, _) in frequent) {
            val card = MaterialCardView(this).apply {
                radius = dp(16).toFloat()
                cardElevation = dp(2).toFloat()
                strokeWidth = dp(1)
                setCardBackgroundColor(Color.TRANSPARENT)
                setStrokeColor(ContextCompat.getColor(this@MainActivity, R.color.glass_stroke))
                isClickable = true
                isFocusable = true
                contentDescription = getString(R.string.frequent_clone_a11y, app.label)
                setOnClickListener { showCloneSheet(app) }
            }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_metal_panel)
                setPadding(dp(6), dp(5), dp(6), dp(4))
            }
            val icon = ImageView(this).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = null
            }
            content.addView(icon, LinearLayout.LayoutParams(dp(38), dp(38)))
            val label = TextView(this).apply {
                text = app.label
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            content.addView(
                label,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(18))
            )
            card.addView(content)
            val itemParams = LinearLayout.LayoutParams(dp(68), dp(66)).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
            frequentAppsStrip.addView(card, itemParams)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun openClone(entry: CloneHistoryStore.CloneEntry) {
        val launch = packageManager.getLaunchIntentForPackage(entry.clonePackage)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
        } else {
            Toast.makeText(this, R.string.toast_clone_not_installed, Toast.LENGTH_SHORT).show()
            renderClones()
        }
    }

    private fun installCloneApk(entry: CloneHistoryStore.CloneEntry) {
        val apkFile = File(entry.apkPath)
        if (!apkFile.exists()) {
            Toast.makeText(this, "Clone APK not found in storage", Toast.LENGTH_SHORT).show()
            return
        }

        val uri = androidx.core.content.FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(installIntent)
    }

    /** Renames a clone in the CloniX list (the launcher name stays as built). */
    private fun renameClone(entry: CloneHistoryStore.CloneEntry) {
        val input = android.widget.EditText(this).apply {
            setText(entry.cloneLabel)
            hint = "Clone name"
            setSingleLine(true)
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename clone")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    history.updateLabel(entry.clonePackage, name)
                    renderClones()
                    Toast.makeText(this, "Renamed to $name", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Shows the virtual device identity generated for this clone at build time. */
    private fun showIdentityDialog(entry: CloneHistoryStore.CloneEntry) {
        if (entry.identityJson.isBlank()) {
            MaterialAlertDialogBuilder(this)
                .setTitle(entry.cloneLabel)
                .setMessage(
                    "This clone has no stored identity. Make a new clone to generate all device IDs."
                )
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val labels = listOf(
            "android_id" to "Android ID (SSAID)",
            "advertising_id" to "Advertising ID (GAID / AAID)",
            "app_set_id" to "App Set ID",
            "firebase_installation_id" to "Firebase Installation ID (FID)",
            "imei" to "IMEI",
            "meid" to "MEID",
            "serial_number" to "Serial Number",
            "wifi_mac" to "Wi-Fi MAC Address",
            "bluetooth_mac" to "Bluetooth MAC Address",
            "iccid" to "ICCID",
            "imsi" to "IMSI",
            "gsf_id" to "GSF ID",
            "oaid" to "OAID",
            "widevine_id" to "Widevine DRM ID",
            "boot_id" to "Boot ID",
            "build_brand" to "Build.BRAND",
            "build_model" to "Build.MODEL",
            "build_manufacturer" to "Build.MANUFACTURER",
            "build_fingerprint" to "Build.FINGERPRINT",
            "build_bootloader" to "Build.BOOTLOADER",
            "build_radio" to "Build.RADIO",
            "sdk_int" to "Build.VERSION.SDK_INT",
            "carrier_name" to "Network Carrier Name",
            "mcc" to "MCC",
            "mnc" to "MNC",
            "sim_country" to "SIM Country",
            "network_country" to "Network Country"
        )
        val text = try {
            val json = org.json.JSONObject(entry.identityJson)
            labels.mapNotNull { (key, label) ->
                val value = json.optString(key, "")
                if (value.isBlank()) null else "$label: $value"
            }.joinToString("\n")
        } catch (_: Exception) {
            ""
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("${entry.cloneLabel} — Device Identity")
            .setMessage(if (text.isBlank()) "No identity values stored for this clone." else text)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmUninstall(entry: CloneHistoryStore.CloneEntry) {
        val isInstalled = try {
            packageManager.getPackageInfo(entry.clonePackage, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }

        if (!isInstalled) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Remove Clone Record")
                .setMessage("Remove ${entry.cloneLabel} from your clones list and delete its stored APK?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Remove") { _, _ ->
                    history.removeCloneAndArtifacts(entry.clonePackage)
                    renderClones()
                }
                .show()
            return
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.uninstall_title)
            .setMessage(getString(R.string.uninstall_message_arg, entry.cloneLabel))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.uninstall) { _, _ ->
                val hasRoot = RootHelper.isRootAvailable()
                val hasShizuku = ShizukuInstaller.isShizukuPermissionGranted()
                if (prefs.isRootInstallEnabled && hasRoot) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val uninstalled = RootHelper.uninstallPackage(entry.clonePackage)
                        withContext(Dispatchers.Main) {
                            if (uninstalled) {
                                history.removeCloneAndArtifacts(entry.clonePackage)
                                renderClones()
                                Toast.makeText(this@MainActivity, "Uninstalled ${entry.cloneLabel}", Toast.LENGTH_SHORT).show()
                            } else {
                                startSystemUninstaller(entry.clonePackage)
                            }
                        }
                    }
                } else if (prefs.isShizukuInstallEnabled && hasShizuku) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val uninstalled = ShizukuInstaller.uninstallPackage(entry.clonePackage)
                        withContext(Dispatchers.Main) {
                            if (uninstalled) {
                                history.removeCloneAndArtifacts(entry.clonePackage)
                                renderClones()
                                Toast.makeText(this@MainActivity, "Uninstalled ${entry.cloneLabel} via Shizuku", Toast.LENGTH_SHORT).show()
                            } else {
                                startSystemUninstaller(entry.clonePackage)
                            }
                        }
                    }
                } else {
                    startSystemUninstaller(entry.clonePackage)
                }
            }
            .show()
    }

    private fun startSystemUninstaller(packageName: String) {
        try {
            startActivity(
                Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))
            )
        } catch (t: Throwable) {
            Log.w(TAG, "unable to start uninstaller", t)
        }
    }

    private fun showCloneSheet(app: AppItem) {
        val dialog = BottomSheetDialog(this)
        val sheet = layoutInflater.inflate(R.layout.sheet_clone, null)
        dialog.setContentView(sheet)

        val title = sheet.findViewById<TextView>(R.id.tv_sheet_app)
        val prefixInput = sheet.findViewById<TextInputEditText>(R.id.edit_prefix)
        val chipGroup = sheet.findViewById<ChipGroup>(R.id.chip_group_count)
        val editCount = sheet.findViewById<TextInputEditText>(R.id.edit_count)
        val btnMinus = sheet.findViewById<MaterialButton>(R.id.btn_count_minus)
        val btnPlus = sheet.findViewById<MaterialButton>(R.id.btn_count_plus)
        val switchNameNumber = sheet.findViewById<MaterialSwitch>(R.id.switch_number_in_name)
        val switchIconNumber = sheet.findViewById<MaterialSwitch>(R.id.switch_number_in_icon)
        val hueSwitch = sheet.findViewById<MaterialSwitch>(R.id.switch_hue)
        val rootSwitch = sheet.findViewById<MaterialSwitch>(R.id.switch_root)
        val startBtn = sheet.findViewById<MaterialButton>(R.id.btn_start_clone)

        title.text = getString(R.string.sheet_title_arg, app.label)
        prefixInput.setText(app.label)

        switchNameNumber.isChecked = true
        switchIconNumber.isChecked = prefs.isBadgeIconsEnabled
        hueSwitch.isChecked = prefs.isAutoHueEnabled

        val hasRoot = RootHelper.isRootAvailable()
        val hasShizuku = ShizukuInstaller.isShizukuPermissionGranted()
        val isDeviceOwner = DeviceOwnerSupport.isDeviceOwner(this)
        val hasSilent = (hasRoot && prefs.isRootInstallEnabled) ||
                (hasShizuku && prefs.isShizukuInstallEnabled) ||
                isDeviceOwner
        val canSilent = hasRoot || hasShizuku || isDeviceOwner

        val tvRootLabel = sheet.findViewById<TextView>(R.id.tv_root_label)
        val tvRootHelper = sheet.findViewById<TextView>(R.id.tv_root_helper)
        if (isDeviceOwner) {
            tvRootLabel?.text = getString(R.string.label_owner_install)
            tvRootHelper?.text = getString(R.string.label_owner_install_hint)
        } else if (hasShizuku && !hasRoot) {
            tvRootLabel?.text = getString(R.string.pref_shizuku_install_setting)
            tvRootHelper?.text = getString(R.string.pref_shizuku_install_desc)
        } else if (hasRoot && hasShizuku) {
            tvRootLabel?.text = "Silent Install (Root / Shizuku)"
            tvRootHelper?.text = "Direct silent background installation without popups"
        } else if (hasRoot) {
            tvRootLabel?.text = getString(R.string.label_root_install)
            tvRootHelper?.text = getString(R.string.label_root_install_hint)
        } else {
            tvRootLabel?.text = getString(R.string.label_silent_unavailable)
            tvRootHelper?.text = getString(R.string.label_silent_unavailable_hint)
        }

        tvRootLabel?.text = getString(R.string.label_standard_install)
        tvRootHelper?.text = getString(R.string.label_standard_install_hint)
        rootSwitch.isEnabled = false
        rootSwitch.isChecked = false

        fun getCount(): Int = editCount.text?.toString()?.toIntOrNull()?.coerceAtLeast(1) ?: 1

        fun setCount(num: Int) {
            val v = num.coerceAtLeast(1)
            editCount.setText(v.toString())
            startBtn.text = if (v == 1) getString(R.string.button_start_clones) else "Create $v Clones"
            when (v) {
                1 -> chipGroup.check(R.id.chip_count_1)
                2 -> chipGroup.check(R.id.chip_count_2)
                3 -> chipGroup.check(R.id.chip_count_3)
                5 -> chipGroup.check(R.id.chip_count_5)
                10 -> chipGroup.check(R.id.chip_count_10)
                else -> chipGroup.clearCheck()
            }
        }

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chip_count_1 -> setCount(1)
                R.id.chip_count_2 -> setCount(2)
                R.id.chip_count_3 -> setCount(3)
                R.id.chip_count_5 -> setCount(5)
                R.id.chip_count_10 -> setCount(10)
            }
        }

        btnMinus.setOnClickListener {
            val current = getCount()
            if (current > 1) setCount(current - 1)
        }

        btnPlus.setOnClickListener {
            val current = getCount()
            setCount(current + 1)
        }

        editCount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val num = s?.toString()?.toIntOrNull() ?: 1
                startBtn.text = if (num == 1) getString(R.string.button_start_clones) else "Create $num Clones"
            }
        })

        startBtn.setOnClickListener {
            val prefix = prefixInput.text?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: app.label
            val cloneCount = getCount()
            dialog.dismiss()

            val request = PendingCloneRequest(
                app = app,
                targetPackages = listOf(app.packageName),
                labelPrefix = prefix,
                cloneCount = cloneCount,
                addNumberName = switchNameNumber.isChecked,
                addNumberIcon = switchIconNumber.isChecked,
                hueEnabled = hueSwitch.isChecked,
                rootInstall = false,
                shizukuInstall = false,
                silent = false
            )
            ensureInstallPermissionThenStart(request)
        }

        dialog.show()
    }

    private fun showBatchCloneSheet(selectedApps: List<AppItem>) {
        if (selectedApps.isEmpty()) return
        val dialog = BottomSheetDialog(this)
        val sheet = layoutInflater.inflate(R.layout.sheet_clone, null)
        dialog.setContentView(sheet)

        val title = sheet.findViewById<TextView>(R.id.tv_sheet_app)
        val hint = sheet.findViewById<TextView>(R.id.tv_sheet_hint)
        val prefixLayout = sheet.findViewById<View>(R.id.til_prefix)
        val chipGroup = sheet.findViewById<ChipGroup>(R.id.chip_group_count)
        val editCount = sheet.findViewById<TextInputEditText>(R.id.edit_count)
        val btnMinus = sheet.findViewById<MaterialButton>(R.id.btn_count_minus)
        val btnPlus = sheet.findViewById<MaterialButton>(R.id.btn_count_plus)
        val switchNameNumber = sheet.findViewById<MaterialSwitch>(R.id.switch_number_in_name)
        val switchIconNumber = sheet.findViewById<MaterialSwitch>(R.id.switch_number_in_icon)
        val hueSwitch = sheet.findViewById<MaterialSwitch>(R.id.switch_hue)
        val rootSwitch = sheet.findViewById<MaterialSwitch>(R.id.switch_root)
        val startBtn = sheet.findViewById<MaterialButton>(R.id.btn_start_clone)

        title.text = getString(R.string.sheet_batch_clone_title, selectedApps.size)
        hint.text = selectedApps.take(3).joinToString { it.label } +
                (if (selectedApps.size > 3) " and ${selectedApps.size - 3} more apps" else "")
        prefixLayout?.isVisible = false

        switchNameNumber.isChecked = true
        switchIconNumber.isChecked = prefs.isBadgeIconsEnabled
        hueSwitch.isChecked = prefs.isAutoHueEnabled

        val hasRoot = RootHelper.isRootAvailable()
        val hasShizuku = ShizukuInstaller.isShizukuPermissionGranted()
        val isDeviceOwner = DeviceOwnerSupport.isDeviceOwner(this)
        val hasSilent = (hasRoot && prefs.isRootInstallEnabled) ||
                (hasShizuku && prefs.isShizukuInstallEnabled) ||
                isDeviceOwner
        val canSilent = hasRoot || hasShizuku || isDeviceOwner

        val tvRootLabel = sheet.findViewById<TextView>(R.id.tv_root_label)
        val tvRootHelper = sheet.findViewById<TextView>(R.id.tv_root_helper)
        if (isDeviceOwner) {
            tvRootLabel?.text = getString(R.string.label_owner_install)
            tvRootHelper?.text = getString(R.string.label_owner_install_hint)
        } else if (hasShizuku && !hasRoot) {
            tvRootLabel?.text = getString(R.string.pref_shizuku_install_setting)
            tvRootHelper?.text = getString(R.string.pref_shizuku_install_desc)
        } else if (hasRoot && hasShizuku) {
            tvRootLabel?.text = "Silent Install (Root / Shizuku)"
            tvRootHelper?.text = "Direct silent background installation without popups"
        } else if (hasRoot) {
            tvRootLabel?.text = getString(R.string.label_root_install)
            tvRootHelper?.text = getString(R.string.label_root_install_hint)
        } else {
            tvRootLabel?.text = getString(R.string.label_silent_unavailable)
            tvRootHelper?.text = getString(R.string.label_silent_unavailable_hint)
        }

        tvRootLabel?.text = getString(R.string.label_standard_install)
        tvRootHelper?.text = getString(R.string.label_standard_install_hint)
        rootSwitch.isEnabled = false
        rootSwitch.isChecked = false

        fun getCount(): Int = editCount.text?.toString()?.toIntOrNull()?.coerceAtLeast(1) ?: 1

        fun updateButtonText() {
            val countPerApp = getCount()
            val totalClones = countPerApp * selectedApps.size
            startBtn.text = "Forge $totalClones Clones ($countPerApp per app)"
        }

        fun setCount(num: Int) {
            val v = num.coerceAtLeast(1)
            editCount.setText(v.toString())
            updateButtonText()
            when (v) {
                1 -> chipGroup.check(R.id.chip_count_1)
                2 -> chipGroup.check(R.id.chip_count_2)
                3 -> chipGroup.check(R.id.chip_count_3)
                5 -> chipGroup.check(R.id.chip_count_5)
                10 -> chipGroup.check(R.id.chip_count_10)
                else -> chipGroup.clearCheck()
            }
        }

        setCount(1)

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chip_count_1 -> setCount(1)
                R.id.chip_count_2 -> setCount(2)
                R.id.chip_count_3 -> setCount(3)
                R.id.chip_count_5 -> setCount(5)
                R.id.chip_count_10 -> setCount(10)
            }
        }

        btnMinus.setOnClickListener {
            val current = getCount()
            if (current > 1) setCount(current - 1)
        }

        btnPlus.setOnClickListener {
            val current = getCount()
            setCount(current + 1)
        }

        editCount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateButtonText()
            }
        })

        startBtn.setOnClickListener {
            val cloneCountPerApp = getCount()
            dialog.dismiss()

            val request = PendingCloneRequest(
                app = null,
                targetPackages = selectedApps.map { it.packageName },
                labelPrefix = null,
                cloneCount = cloneCountPerApp,
                addNumberName = switchNameNumber.isChecked,
                addNumberIcon = switchIconNumber.isChecked,
                hueEnabled = hueSwitch.isChecked,
                rootInstall = false,
                shizukuInstall = false,
                silent = false
            )
            exitAppsSelectionMode()
            bottomNav.selectedItemId = R.id.nav_clones
            ensureInstallPermissionThenStart(request)
        }

        dialog.show()
    }

    private fun ensureInstallPermissionThenStart(request: PendingCloneRequest) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingRequest = request
            Snackbar.make(appRecycler, R.string.install_permission_rationale, Snackbar.LENGTH_LONG)
                .setAction(android.R.string.ok) {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "no unknown-app settings entry", t)
                        Toast.makeText(this, R.string.toast_open_settings_failed, Toast.LENGTH_LONG).show()
                    }
                }
                .show()
            return
        }
        requestNotificationThenStart(request)
    }

    private fun requestNotificationThenStart(request: PendingCloneRequest) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingRequest = request
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        pendingRequest = null
        startCloneService(request)
    }

    private fun startCloneService(request: PendingCloneRequest) {
        val intent = Intent(this, CloneService::class.java).apply {
            if (request.targetPackages.size == 1 && request.app != null) {
                putExtra(CloneService.EXTRA_TARGET_PACKAGE, request.targetPackages[0])
                putExtra(CloneService.EXTRA_APP_LABEL, request.labelPrefix ?: request.app.label)
            } else {
                putStringArrayListExtra(CloneService.EXTRA_TARGET_PACKAGES, ArrayList(request.targetPackages))
                if (!request.labelPrefix.isNullOrBlank()) {
                    putExtra(CloneService.EXTRA_APP_LABEL, request.labelPrefix)
                }
            }
            putExtra(CloneService.EXTRA_CLONE_COUNT, request.cloneCount)
            putExtra(CloneService.EXTRA_ADD_NUMBER_NAME, request.addNumberName)
            putExtra(CloneService.EXTRA_ADD_NUMBER_ICON, request.addNumberIcon)
            putExtra(CloneService.EXTRA_HUE_ENABLED, request.hueEnabled)
            putExtra(CloneService.EXTRA_ROOT_INSTALL, request.rootInstall)
            putExtra(CloneService.EXTRA_SHIZUKU_INSTALL, request.shizukuInstall)
            putExtra(CloneService.EXTRA_SILENT, request.silent)
        }
        ContextCompat.startForegroundService(this, intent)

        if (request.targetPackages.size == 1 && request.app != null) {
            Toast.makeText(
                this,
                resources.getQuantityString(
                    R.plurals.toast_clones_started,
                    request.cloneCount, request.cloneCount, request.app.label
                ),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            Toast.makeText(
                this,
                "Forging clones for ${request.targetPackages.size} apps…",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
