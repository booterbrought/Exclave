/******************************************************************************
 *                                                                            *
 * Copyright (C) 2026 by Exclave contributors                                 *
 *                                                                            *
 * This program is free software: you can redistribute it and/or modify       *
 * it under the terms of the GNU General Public License as published by       *
 *  (at your option) any later version.                                       *
 *                                                                            *
 * This program is distributed in the hope that it will be useful,            *
 * but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 * GNU General Public License for more details.                               *
 *                                                                            *
 * You should have received a copy of the GNU General Public License          *
 * along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                            *
 ******************************************************************************/

package io.nekohasekai.sagernet.bg

import android.content.Context
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteWorkManager
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.TunImplementation
import io.nekohasekai.sagernet.bg.test.V2RayTestInstance
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CancellationException
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.SPEED_TEST_CONNECT_TIMEOUT
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

object WhiteFinder {

    fun speedTestNameFilterWords(): List<String> =
        DataStore.speedTestNameFilter.split(',', ';', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun candidates(excludeId: Long): List<ProxyEntity> {
        val words = speedTestNameFilterWords()
        if (words.isEmpty()) return emptyList()
        return SagerDatabase.proxyDao.getAll().filter { p ->
            p.id != excludeId && words.any { p.displayName().lowercase().contains(it) }
        }
    }

    private fun cellularNetwork(context: Context): Network? {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.let {
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } == true
        }
    }

    private fun resolveMobileTarget(): ProxyEntity? {
        val explicit = DataStore.netTarget(NetworkSwitcher.ROLE_MOBILE)
        if (!explicit.isNullOrEmpty()) {
            return when {
                explicit.startsWith("p:") -> SagerDatabase.proxyDao.getById(
                    explicit.removePrefix("p:").toLongOrNull() ?: return null
                )
                explicit.startsWith("g:") -> SagerDatabase.groupDao.getById(
                    explicit.removePrefix("g:").toLongOrNull() ?: return null
                )?.let { GroupSwitcher.pickProfile(it.id) }
                else -> null
            }
        }
        val group = SagerDatabase.groupDao.allGroups()
            .firstOrNull { DataStore.groupNetRole(it.id) == NetworkSwitcher.ROLE_MOBILE } ?: return null
        return GroupSwitcher.pickProfile(group.id)
    }

    /**
     * Test one profile with a throwaway core. When [cellular] is set, the whole process is
     * bound to the mobile network for the duration, so the test runs over mobile data even
     * while the device is on Wi-Fi.
     */
    private suspend fun testAlive(profile: ProxyEntity, cellular: Network?, context: Context): Boolean {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        if (cellular != null && cm != null) cm.bindProcessToNetwork(cellular)
        try {
            val socksPort = ServerSocket(0).use { it.localPort }
            val protectPath = if (DataStore.tunImplementation == TunImplementation.SYSTEM
                && DataStore.serviceMode == Key.MODE_VPN
                && SagerNet.started && DataStore.startedProfile > 0
            ) {
                SagerNet.deviceStorage.noBackupFilesDir.toString() + "/protect_path"
            } else ""
            V2RayTestInstance(profile, DataStore.connectionTestURL, SPEED_TEST_CONNECT_TIMEOUT, protectPath, socksPort).use {
                return it.startAndTestConnection() >= 0
            }
        } catch (e: Exception) {
            Logs.w(e)
            return false
        } finally {
            if (cellular != null && cm != null) cm.bindProcessToNetwork(null)
        }
    }

    /**
     * Update all subscriptions without UI feedback (changelog popups suppressed),
     * used before sweeps so candidates are tested against a fresh server list.
     * Skipped for groups already mid-update; failures are logged and ignored.
     */
    suspend fun updateSubscriptionsSilently() {
        val oldUi = GroupManager.userInterface
        GroupManager.userInterface = null
        try {
            SagerDatabase.groupDao.subscriptions().forEach { group ->
                if (group.subscription == null) return@forEach
                if (group.id in GroupUpdater.updating) return@forEach
                try {
                    GroupUpdater.executeUpdate(group, false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Logs.w(e)
                }
            }
        } finally {
            GroupManager.userInterface = oldUi
        }
    }

    /**
     * Test white candidates one by one. [bindCellular]: bind the process to the mobile
     * network during the test (used while the device is on Wi-Fi). [switchIfMobile]:
     * on success actually switch the running profile (used when the current network is
     * mobile); on Wi-Fi only assign the found profile as the mobile target.
     */
    suspend fun sweep(bindCellular: Boolean, switchIfMobile: Boolean, context: Context): String {
        updateSubscriptionsSilently()
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        var bound = false
        try {
            val cellular: Network? = if (bindCellular) {
                val c = cellularNetwork(context) ?: return "no mobile network available"
                cm?.bindProcessToNetwork(c)
                bound = true
                c
            } else null

            val runningId = DataStore.startedProfile
            val targetProfile = resolveMobileTarget()
            if (targetProfile != null && targetProfile.id != runningId) {
                if (testAlive(targetProfile, cellular, context)) {
                    return assignAndMaybeSwitch(targetProfile, switchIfMobile)
                }
            }
            for (cand in candidates(runningId)) {
                if (cand.id == runningId) continue
                if (testAlive(cand, cellular, context)) {
                    return assignAndMaybeSwitch(cand, switchIfMobile)
                }
            }
            return "no working white server found"
        } finally {
            if (bound && cm != null) cm.bindProcessToNetwork(null)
        }
    }

    private suspend fun assignAndMaybeSwitch(profile: ProxyEntity, switchIfMobile: Boolean): String {
        DataStore.putNetTarget(NetworkSwitcher.ROLE_MOBILE, "p:${profile.id}")
        DataStore.autoSwitchSuppressed = true
        if (switchIfMobile) {
            GroupSwitcher.switchToProfile(profile.id, BaseService.State.Connected)
        }
        GroupManager.postReload(DataStore.currentGroupId())
        return "assigned: ${profile.displayName()}"
    }

    /**
     * Pre-test while on Wi-Fi: check the current mobile target through the mobile network;
     * if it is dead, sweep white candidates and assign the first working one as the new
     * mobile target (no switching while on Wi-Fi).
     */
    suspend fun pretestSweep(context: Context): String {
        if (NetworkSwitcher.detectNetworkRole() == NetworkSwitcher.ROLE_MOBILE) return "already on mobile network"
        return sweep(bindCellular = true, switchIfMobile = false, context)
    }

    /** Manual auto-search over the current network. */
    suspend fun autoFindWhite(context: Context): String {
        val role = NetworkSwitcher.detectNetworkRole()
        val bindCellular = role != NetworkSwitcher.ROLE_MOBILE
        val switchIfMobile = role == NetworkSwitcher.ROLE_MOBILE
        return sweep(bindCellular, switchIfMobile, context)
    }

}

object WhitePretestUpdater {

    const val WORK_NAME = "WhitePretestUpdater"

    suspend fun reconfigure() {
        RemoteWorkManager.getInstance(app).cancelUniqueWork(WORK_NAME)
        if (!DataStore.autoPretestWhites) return
        RemoteWorkManager.getInstance(app).enqueueUniquePeriodicWork(
            WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequest.Builder(UpdateTask::class.java, 30, TimeUnit.MINUTES).build()
        )
    }

    class UpdateTask(
        appContext: Context, params: WorkerParameters
    ) : CoroutineWorker(appContext, params) {

        override suspend fun doWork(): Result {
            if (NetworkSwitcher.detectNetworkRole() == NetworkSwitcher.ROLE_MOBILE) return Result.success()
            WhiteFinder.pretestSweep(applicationContext)
            return Result.success()
        }
    }

}
