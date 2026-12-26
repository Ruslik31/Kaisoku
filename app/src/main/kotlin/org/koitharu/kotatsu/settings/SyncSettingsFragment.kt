package org.koitharu.kotatsu.settings

import android.accounts.AccountManager
import android.os.Bundle
import android.view.View
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentResultListener
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.nav.router
import org.koitharu.kotatsu.core.ui.BasePreferenceFragment
import org.koitharu.kotatsu.core.util.ext.copyToClipboard
import org.koitharu.kotatsu.core.util.ext.getDisplayMessage
import org.koitharu.kotatsu.core.util.ext.getCopyableErrorDetails
import org.koitharu.kotatsu.core.util.ext.viewLifecycleScope
import org.koitharu.kotatsu.sync.data.SyncSettings
import org.koitharu.kotatsu.sync.domain.SyncController
import org.koitharu.kotatsu.sync.drive.DriveAuthorization
import org.koitharu.kotatsu.sync.drive.DriveAuthorizationErrorPolicy
import org.koitharu.kotatsu.sync.drive.DriveContentSection
import org.koitharu.kotatsu.sync.drive.DriveSyncProgress
import org.koitharu.kotatsu.sync.drive.GoogleDriveApi
import org.koitharu.kotatsu.sync.extended.drive.ExtendedDriveProtocol
import org.koitharu.kotatsu.sync.drive.GoogleDriveAuth
import org.koitharu.kotatsu.sync.drive.GoogleDriveSyncRepository
import org.koitharu.kotatsu.sync.drive.GoogleDriveWorker
import org.koitharu.kotatsu.sync.drive.SyncBackend
import org.koitharu.kotatsu.sync.drive.SyncBackendSettings
import org.koitharu.kotatsu.sync.ui.SyncHostDialogFragment
import javax.inject.Inject

@AndroidEntryPoint
class SyncSettingsFragment : BasePreferenceFragment(R.string.sync_settings), FragmentResultListener {

    @Inject
    lateinit var syncSettings: SyncSettings

    @Inject
    lateinit var syncController: SyncController
    @Inject
    lateinit var backendSettings: SyncBackendSettings
    @Inject
    lateinit var driveAuth: GoogleDriveAuth
    @Inject
    lateinit var driveRepository: GoogleDriveSyncRepository
    @Inject
    lateinit var driveScheduler: GoogleDriveWorker.Scheduler
    @Inject
    lateinit var serverExtendedScheduler: org.koitharu.kotatsu.sync.extended.appserver.ServerExtendedWorker.Scheduler
    @Inject
    lateinit var serverExtendedRepository: org.koitharu.kotatsu.sync.extended.appserver.ServerExtendedSyncRepository
    @Inject
    lateinit var extendedDriveRepository: org.koitharu.kotatsu.sync.extended.drive.ExtendedDriveRepository


    private val driveAuthorizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) driveAction {
            confirmAccount(driveAuth.authorizationFromIntent(result.data).value)
        }
    }

    private fun driveAction(block: suspend () -> Unit) {
        viewLifecycleScope.launch {
            try { block() } catch (e: Exception) { handleDriveAuthorizationError(e) }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_sync)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        childFragmentManager.setFragmentResultListener(SyncHostDialogFragment.REQUEST_KEY, viewLifecycleOwner, this)
        bindProviderControls()
        bindSummaries()
        viewLifecycleScope.launch {
            driveRepository.progress.collect { progress -> if (progress.stage == DriveSyncProgress.Stage.IDLE) bindDriveSummary() else bindDriveProgress(progress) }
        }
    }

    override fun onResume() {
        super.onResume()
        bindSummaries()
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        return when (preference.key) {
            SyncBackendSettings.KEY_DRIVE_AUTHORIZE -> { authorizeDrive(); true }
            SyncBackendSettings.KEY_DRIVE_SYNC_NOW -> { enqueueDrive(); true }
            SyncBackendSettings.KEY_DRIVE_DISCONNECT -> { selectBackend(SyncBackend.NONE); true }
            "drive_resume" -> {
                MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.extended_drive_resume_description)
                    .setPositiveButton(android.R.string.ok) { _, _ -> enqueueDrive(resume = true) }
                    .setNegativeButton(android.R.string.cancel, null).show()
                true
            }
            "drive_details" -> { showDetails(); true }
            "drive_revoke" -> {
                MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.drive_revoke_info)
                    .setPositiveButton(R.string.drive_revoke) { _, _ -> driveAction {
                        val email = backendSettings.accountEmail ?: return@driveAction authorizeDrive()
                        driveAuth.revoke(email)
                        selectBackend(SyncBackend.NONE)
                    } }.setNegativeButton(android.R.string.cancel, null).show()
                true
            }

            SyncSettings.KEY_SYNC_URL -> {
                SyncHostDialogFragment.show(childFragmentManager, null)
                true
            }

            SyncSettings.KEY_SYNC -> {
                if (backendSettings.backend != SyncBackend.KAISOKU_SERVER) {
                    selectServerBackend()
                    return true
                }
                val am = AccountManager.get(requireContext())
                val accountType = getString(R.string.account_type_sync)
                val account = am.getAccountsByType(accountType).firstOrNull()
                if (account == null) {
                    syncController.addAccount(requireActivity()) {
                        bindSummaries()
                    }
                } else {
                    if (!router.openSystemSyncSettings(account)) {
                        Snackbar.make(listView, R.string.operation_not_supported, Snackbar.LENGTH_SHORT).show()
                    }
                }
                true
            }

            SyncSettings.KEY_LOGOUT -> {
                val am = AccountManager.get(requireContext())
                val accountType = getString(R.string.account_type_sync)
                val account = am.getAccountsByType(accountType).firstOrNull()
                if(account != null) {
                    syncController.removeAccount(requireActivity(), account) {
                        viewLifecycleScope.launch(Dispatchers.IO) {
                            stopExtendedSync()
                        }
                        bindSummaries()
                    }
                }
                true
            }

            else -> super.onPreferenceTreeClick(preference)
        }
    }

    override fun onFragmentResult(requestKey: String, result: Bundle) {
        viewLifecycleScope.launch(Dispatchers.IO) {
            stopExtendedSync()
        }
        bindSummaries()
    }

    private suspend fun stopExtendedSync() {
        serverExtendedScheduler.unschedule()
        try { serverExtendedRepository.disable() }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            withContext(Dispatchers.Main) {
                view?.let { current ->
                    Snackbar.make(current, error.getDisplayMessage(resources), Snackbar.LENGTH_LONG)
                        .setAction(R.string.copy) {
                            context?.copyToClipboard(getString(R.string.error), error.getCopyableErrorDetails())
                        }.show()
                }
            }
        }
    }

    private fun bindHostSummary() {
        val preference = findPreference<Preference>(SyncSettings.KEY_SYNC_URL) ?: return
        preference.summary = syncSettings.syncUrl
    }

    private fun bindSummaries() {
        findPreference<ListPreference>(SyncBackendSettings.KEY_BACKEND)?.value = backendSettings.backend.name
        bindHostSummary()
        bindSyncSummary()
        bindDriveSummary()
    }

    private fun bindProviderControls() {
        findPreference<ListPreference>(SyncBackendSettings.KEY_BACKEND)?.setOnPreferenceChangeListener { _, value ->
            val backend = runCatching { SyncBackend.valueOf(value.toString()) }.getOrNull() ?: return@setOnPreferenceChangeListener false
            when (backend) {
                SyncBackend.GOOGLE_DRIVE -> authorizeDrive()
                SyncBackend.KAISOKU_SERVER -> selectServerBackend()
                SyncBackend.NONE -> selectBackend(SyncBackend.NONE)
            }
            false
        }
        findPreference<ListPreference>(SyncBackendSettings.KEY_DRIVE_INTERVAL)?.run {
            value = backendSettings.intervalMinutes.toString()
            setOnPreferenceChangeListener { _, value ->
                backendSettings.intervalMinutes = value.toString().toInt()
                rescheduleDrive()
                true
            }
        }
        findPreference<SwitchPreferenceCompat>(SyncBackendSettings.KEY_DRIVE_WIFI_ONLY)?.run {
            isChecked = backendSettings.isWifiOnly
            setOnPreferenceChangeListener { _, value ->
                backendSettings.isWifiOnly = value as Boolean
                rescheduleDrive()
                true
            }
        }
        findPreference<SwitchPreferenceCompat>(SyncBackendSettings.KEY_DRIVE_SYNC_ON_START)?.run {
            isChecked = backendSettings.isSyncOnStart
            setOnPreferenceChangeListener { _, value ->
                backendSettings.isSyncOnStart = value as Boolean
                true
            }
        }
        val sections = findPreference<MultiSelectListPreference>(SyncBackendSettings.KEY_DRIVE_CONTENT)!!
        sections.entryValues = sectionKeys().toTypedArray()
        sections.entries = sectionLabels().toTypedArray()
        sections.setOnPreferenceChangeListener { _, raw ->
            val owner = backendSettings.permissionId ?: return@setOnPreferenceChangeListener false
            val keys = (raw as Set<*>).filterIsInstance<String>().toSet()
            driveAction {
                val account = GoogleDriveApi.DriveUser(owner, backendSettings.accountName, backendSettings.accountEmail)
                val automatic = withContext(Dispatchers.IO) { extendedDriveRepository.storage.configuration().automatic }
                applySelection(account, keys, automatic)
                driveScheduler.schedule()
                bindSummaries()
            }
            false
        }
        findPreference<SwitchPreferenceCompat>("drive_extra_auto")?.setOnPreferenceChangeListener { _, raw ->
            driveAction {
                backendSettings.invalidate()
                withContext(Dispatchers.IO) { extendedDriveRepository.storage.setAutomatic(raw as Boolean) }
                driveScheduler.schedule()
                bindSummaries()
            }
            false
        }
    }

    private fun sectionKeys() = DriveContentSection.entries.map { it.name } + ExtendedDriveProtocol.namespaces
    private fun sectionLabels() = resources.getStringArray(R.array.drive_content_sections).toList() +
        listOf(R.string.extended_drive_chapters, R.string.extended_drive_links, R.string.extended_drive_metadata,
            R.string.extended_drive_libraries, R.string.extended_drive_imports).map { getString(R.string.drive_extra_name, getString(it)) }

    private suspend fun applySelection(user: GoogleDriveApi.DriveUser, keys: Set<String>, automatic: Boolean) {
        backendSettings.invalidate()
        backendSettings.contentSections = DriveContentSection.entries.filterTo(hashSetOf()) { it.name in keys }
        extendedDriveRepository.configure(user, keys.intersect(ExtendedDriveProtocol.namespaces), automatic)
    }

    private fun selectServerBackend() {
        val am = AccountManager.get(requireContext())
        val account = am.getAccountsByType(getString(R.string.account_type_sync)).firstOrNull()
        if (account == null) {
            syncController.addAccount(requireActivity()) { added ->
                if (added != null) selectBackend(SyncBackend.KAISOKU_SERVER) else bindSummaries()
            }
        } else {
            selectBackend(SyncBackend.KAISOKU_SERVER)
        }
    }

    private fun selectBackend(backend: SyncBackend) {
        backendSettings.backend = backend
        if (backend != SyncBackend.GOOGLE_DRIVE) backendSettings.forgetAccount()
        val am = AccountManager.get(requireContext())
        val account = am.getAccountsByType(getString(R.string.account_type_sync)).firstOrNull()
        if (account != null) syncController.setEnabled(
            account,
            syncFavorites = backend == SyncBackend.KAISOKU_SERVER,
            syncHistory = backend == SyncBackend.KAISOKU_SERVER,
        )
        viewLifecycleScope.launch(Dispatchers.Default) {
            if (backend == SyncBackend.GOOGLE_DRIVE) driveScheduler.schedule() else driveScheduler.unschedule()
            if (backend == SyncBackend.KAISOKU_SERVER) serverExtendedScheduler.schedule()
            else serverExtendedScheduler.unschedule()
            if (backend == SyncBackend.KAISOKU_SERVER) syncController.requestFullSync()
        }
        bindSummaries()
    }

    private fun enqueueDrive(resume: Boolean = false) = driveAction {
        if (backendSettings.permissionId == null) { authorizeDrive(); return@driveAction }
        driveScheduler.startNow(resume = resume)
        bindSummaries()
        Snackbar.make(listView, R.string.drive_sync_queued, Snackbar.LENGTH_SHORT).show()
    }

    private fun authorizeDrive() = driveAction {
        when (val result = driveAuth.authorize(requireActivity(), choose = true)) {
            is DriveAuthorization.Token -> confirmAccount(result.value)
            is DriveAuthorization.Resolution -> driveAuthorizationLauncher.launch(IntentSenderRequest.Builder(result.pendingIntent).build())
        }
    }

    private suspend fun confirmAccount(token: String) {
        val user = driveRepository.profile(token)
        val old = withContext(Dispatchers.IO) { extendedDriveRepository.storage.configuration() }
        val allowed = old.permissionId == user.permissionId && old.enabled
        val keys = sectionKeys()
        val chosen = backendSettings.contentSections.mapTo(hashSetOf()) { it.name }
        if (allowed) chosen += old.namespaces
        val expected = backendSettings.generation
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.drive_consent, user.emailAddress ?: user.displayName ?: user.permissionId))
            .setMultiChoiceItems(sectionLabels().toTypedArray(), BooleanArray(keys.size) { keys[it] in chosen }) { _, index, checked ->
                if (checked) chosen.add(keys[index]) else chosen.remove(keys[index])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.drive_use) { _, _ -> driveAction {
                if (backendSettings.generation != expected) return@driveAction
                driveScheduler.unschedule()
                backendSettings.connect(user)
                applySelection(user, chosen, allowed && old.automatic)
                selectBackend(SyncBackend.GOOGLE_DRIVE)
                if (chosen.isNotEmpty()) driveScheduler.startNow()
            } }.show()
    }

    private fun rescheduleDrive() {
        if (backendSettings.backend == SyncBackend.GOOGLE_DRIVE) driveAction { driveScheduler.schedule(); bindSummaries() }
    }

    private fun bindDriveSummary() {
        val active = backendSettings.backend == SyncBackend.GOOGLE_DRIVE
        findPreference<Preference>("sync_drive_category")?.isVisible = active
        findPreference<Preference>("sync_server_category")?.isVisible = backendSettings.backend == SyncBackend.KAISOKU_SERVER
        findPreference<Preference>(SyncBackendSettings.KEY_DRIVE_AUTHORIZE)?.apply {
            setTitle(if (backendSettings.permissionId == null) R.string.drive_connect else R.string.drive_change)
            summary = backendSettings.accountEmail ?: backendSettings.accountName
        }
        findPreference<Preference>(SyncBackendSettings.KEY_DRIVE_SYNC_ON_START)?.isEnabled = backendSettings.intervalMinutes > 0
        if (!active) return
        val generation = backendSettings.generation
        driveAction {
            val (config, pending) = withContext(Dispatchers.IO) {
                val config = extendedDriveRepository.storage.configuration()
                config to (backendSettings.permissionId?.let { extendedDriveRepository.hasPending(it) } == true)
            }
            if (generation != backendSettings.generation) return@driveAction
            val extra = config.enabled && config.permissionId == backendSettings.permissionId
            val selected = backendSettings.contentSections.mapTo(hashSetOf()) { it.name }
            if (extra) selected += config.namespaces
            findPreference<MultiSelectListPreference>(SyncBackendSettings.KEY_DRIVE_CONTENT)?.apply {
                values = selected
                summary = sectionKeys().zip(sectionLabels()).filter { it.first in selected }.joinToString(", ") { it.second }
            }
            findPreference<SwitchPreferenceCompat>("drive_extra_auto")?.apply {
                isVisible = extra && backendSettings.intervalMinutes > 0
                isChecked = config.automatic
            }
            findPreference<Preference>("drive_resume")?.isVisible = pending
            findPreference<Preference>("drive_revoke")?.isVisible = backendSettings.accountEmail != null
            findPreference<Preference>(SyncBackendSettings.KEY_DRIVE_SYNC_NOW)?.isEnabled = selected.isNotEmpty()
            bindDriveProgress(driveRepository.progress.value, selected.isEmpty())
        }
    }

    private fun bindDriveProgress(progress: DriveSyncProgress, empty: Boolean = false) {
        val text = mutableListOf<String>()
        val stage = when (progress.stage) {
            DriveSyncProgress.Stage.AUTHORIZING -> R.string.drive_sync_authorizing
            DriveSyncProgress.Stage.DOWNLOADING -> R.string.drive_sync_downloading
            DriveSyncProgress.Stage.MERGING -> R.string.drive_sync_merging
            DriveSyncProgress.Stage.PREPARING -> R.string.drive_sync_preparing
            DriveSyncProgress.Stage.UPLOADING -> R.string.drive_sync_uploading
            DriveSyncProgress.Stage.IDLE -> null
        }
        val date = java.text.DateFormat.getDateTimeInstance()
        if (stage != null) text += getString(stage)
        else if (empty) text += getString(R.string.drive_empty)
        else {
            backendSettings.lastSyncError?.let(text::add)
            if (backendSettings.retryAt > System.currentTimeMillis())
                text += getString(R.string.drive_retry_at, date.format(java.util.Date(backendSettings.retryAt)))
            if (backendSettings.isWifiOnly && requireContext().getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered)
                text += getString(R.string.drive_wait_net)
            if (backendSettings.intervalMinutes > 0 && !android.content.ContentResolver.getMasterSyncAutomatically())
                text += getString(R.string.drive_master_off)
        }
        if (backendSettings.lastSyncTimestamp > 0)
            text += getString(R.string.drive_last_ok, date.format(java.util.Date(backendSettings.lastSyncTimestamp)))
        findPreference<Preference>("drive_status")?.summary = text.joinToString("\n").ifEmpty { getString(R.string.drive_ready) }
    }

    private fun showDetails() {
        val report = backendSettings.diagnostic.ifBlank { getString(R.string.drive_ready) }
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.drive_details).setMessage(report)
            .setPositiveButton(R.string.close, null)
            .setNeutralButton(R.string.copy) { _, _ -> requireContext().copyToClipboard(getString(R.string.google_drive), report) }
            .setNegativeButton(R.string.drive_inspect_space) { _, _ -> driveAction {
                val quota = driveRepository.storageQuota()
                fun size(value: String?) = value?.toLongOrNull()?.let { android.text.format.Formatter.formatFileSize(requireContext(), it) }
                    ?: getString(R.string.unknown)
                MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.drive_inspect_space)
                    .setMessage(getString(R.string.drive_space, size(quota?.usage), size(quota?.limit)))
                    .setPositiveButton(R.string.close, null).show()
            } }.show()
    }

    private fun handleDriveAuthorizationError(error: Throwable) {
        if (error is CancellationException) throw error
        if (error is ApiException && error.statusCode == CommonStatusCodes.CANCELED) return
        if (
            error is ApiException &&
            DriveAuthorizationErrorPolicy.isApiConsoleSetupError(error.statusCode, error.message)
        ) {
            showDriveSetupError()
            return
        }
        if (error is ApiException && error.statusCode == CommonStatusCodes.API_NOT_CONNECTED) {
            showDriveApiUnavailableError()
            return
        }
        view?.let {
            Snackbar.make(it, error.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
        }
    }

    private fun showDriveSetupError() {
        val identity = driveAuth.getClientIdentity()
        val fingerprints = identity.sha1Fingerprints.joinToString("\n").ifEmpty { getString(R.string.unknown) }
        val details = getString(R.string.drive_setup_required, identity.packageName, fingerprints)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.drive_setup_required_title)
            .setMessage(details)
            .setPositiveButton(R.string.copy) { _, _ ->
                requireContext().copyToClipboard(getString(R.string.google_drive), identity.asPlainText())
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showDriveApiUnavailableError() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.drive_api_unavailable_title)
            .setMessage(R.string.drive_api_unavailable)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    private fun bindSyncSummary() {
        viewLifecycleScope.launch {
            val account = withContext(Dispatchers.Default) {
                val type = getString(R.string.account_type_sync)
                AccountManager.get(requireContext()).getAccountsByType(type).firstOrNull()
            }
            findPreference<Preference>(SyncSettings.KEY_SYNC)?.run {
                summary = when {
                    account == null -> getString(R.string.sync_login)
                    syncController.isEnabled(account) -> {
                        val enabledSync = ArrayList<String>()
                        if(syncController.isFavouritesEnabled(account)) enabledSync.add(getString(R.string.favourites))
                        if(syncController.isHistoryEnabled(account)) enabledSync.add(getString(R.string.history))

                        account.name + enabledSync.joinToString(", ", " (", ")")
                    }
                    else -> getString(R.string.disabled)
                }
            }
            findPreference<Preference>(SyncSettings.KEY_SYNC_URL)?.isEnabled = account != null
            findPreference<Preference>(SyncSettings.KEY_LOGOUT)?.isEnabled = account != null
        }
    }
}
