package com.tawheedxd.appsequencer

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.text.Normalizer

internal data class InstalledDnsApp(
    val uid: Int,
    val packageName: String,
    val label: String,
    val firstInstalledAt: Long,
    val sharedUid: Boolean
)

internal class DnsAppIdentityResolver(private val lookup: (Int) -> List<InstalledDnsApp>?) {
    private val candidatesByUid = mutableMapOf<Int, List<InstalledDnsApp>?>()

    constructor(context: Context) : this({ uid -> lookupInstalledApp(context.packageManager, uid) })

    fun resolve(data: JSONObject): JSONObject {
        val resolved = JSONObject().apply {
            data.keys().forEach { name -> put(name, data.get(name)) }
        }
        val rawUid = integer(data.opt("uid")) ?: return resolved
        if (rawUid !in 1..Int.MAX_VALUE.toLong()) return resolved
        val uid = rawUid.toInt()
        val originalName = data.opt("appName")
        if (originalName != null && originalName != JSONObject.NULL &&
            (originalName !is String || (!originalName.isBlank() && !isUnnamed(originalName, uid)))) return resolved
        val recordedAt = integer(data.opt("time")) ?: return resolved
        if (recordedAt <= 0L) return resolved
        val originalPackage = data.opt("packageName")
        if (originalPackage != null && originalPackage != JSONObject.NULL && originalPackage !is String) return resolved
        if (!candidatesByUid.containsKey(uid)) {
            candidatesByUid[uid] = try {
                lookup(uid)?.toList()
            } catch (_: Exception) {
                null
            }
        }
        val candidate = candidatesByUid[uid]?.singleOrNull() ?: return resolved
        if (candidate.uid != uid || candidate.sharedUid || candidate.firstInstalledAt <= 0L ||
            recordedAt < candidate.firstInstalledAt) return resolved
        if (candidate.packageName.isBlank() || candidate.packageName.length > 255 ||
            '\u0000' in candidate.packageName) return resolved
        if (originalPackage is String && originalPackage.isNotEmpty() &&
            originalPackage != candidate.packageName && originalPackage != "no_package_$uid" &&
            originalPackage != "empty_package_name") return resolved
        if (candidate.label.isBlank() || candidate.label.length > 512 || '\u0000' in candidate.label ||
            isUnnamed(candidate.label, uid)) return resolved
        return resolved.put("appName", candidate.label)
    }

    private fun integer(value: Any?): Long? = when (value) {
        is Byte -> value.toLong()
        is Short -> value.toLong()
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private fun isUnnamed(value: String, uid: Int): Boolean =
        Normalizer.normalize(value, Normalizer.Form.NFKC).trim()
            .matches(Regex("(?:Unnamed|未命名)\\s*\\(\\s*$uid\\s*\\)"))

    companion object {
        @Suppress("DEPRECATION")
        private fun lookupInstalledApp(packageManager: PackageManager, uid: Int): List<InstalledDnsApp>? {
            val packageName = packageManager.getPackagesForUid(uid)?.singleOrNull() ?: return null
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            val applicationInfo = packageInfo.applicationInfo ?: return null
            if (packageInfo.packageName != packageName || applicationInfo.uid != uid) return null
            return listOf(InstalledDnsApp(
                uid = applicationInfo.uid,
                packageName = packageName,
                label = packageManager.getApplicationLabel(applicationInfo).toString(),
                firstInstalledAt = packageInfo.firstInstallTime,
                sharedUid = !packageInfo.sharedUserId.isNullOrEmpty()
            ))
        }
    }
}
