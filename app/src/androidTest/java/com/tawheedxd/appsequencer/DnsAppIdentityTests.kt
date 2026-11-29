package com.tawheedxd.appsequencer

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject
import java.util.UUID

object DnsAppIdentityTests {
    private const val BASE_TIME = 1767225600000L
    private const val TEST_UID = 10351
    private const val EXODUS_PACKAGE = "exodusmovement.exodus"

    fun tests(context: Context): List<Pair<String, () -> Unit>> = listOf(
        "dnsIdentityFillsExodusWithoutChangingOriginalOrOtherColumns" to {
            val source = row().put("packageName", "empty_package_name")
            val resolver = resolver()
            val resolved = verify(resolver, source, "Exodus")
            check(resolved.length() == 31 && source.length() == 31)
            check(resolved.getString("packageName") == "empty_package_name")
        },
        "dnsIdentityRecognizesOnlyBlankOrExactUidPlaceholders" to {
            val resolver = resolver()
            listOf("", " \t\n", "Unnamed($TEST_UID)", "Unnamed ($TEST_UID)",
                "Unnamed（$TEST_UID）", "Unnamed （$TEST_UID）", "未命名($TEST_UID)",
                "未命名 ($TEST_UID)", "未命名（$TEST_UID）", "未命名 （$TEST_UID）", "未命名（ $TEST_UID ）",
                "  未命名　（　１０３５１　）  ", " Unnamed($TEST_UID)", "Unnamed($TEST_UID) ",
                "Unnamed  (  $TEST_UID  )").forEach { label ->
                verify(resolver, row().put("appName", label), "Exodus")
            }
            verify(resolver, row().apply { remove("appName") }, "Exodus")
            verify(resolver, row().put("appName", JSONObject.NULL), "Exodus")
        },
        "dnsIdentityPreservesKnownLabelsAndInexactPlaceholders" to {
            val resolver = resolver()
            listOf("Exodus", "Known application", "Unnamed", "未命名", "Unnamed (${TEST_UID + 1})",
                "未命名（${TEST_UID + 1}）", "未命名（ １０３５２ ）", "unnamed($TEST_UID)",
                "Unknown($TEST_UID)", "Unnamed [$TEST_UID]", "未命名（$TEST_UID）附註",
                "未 命名($TEST_UID)").forEach { label ->
                verify(resolver, row().put("appName", label))
            }
            verify(resolver, row().put("appName", 7))
        },
        "dnsIdentityRejectsInvalidUidsAndCandidateUidMismatch" to {
            listOf<Any>(-1L, 0L, Int.MAX_VALUE.toLong() + 1, TEST_UID.toString(), 10351.5, JSONObject.NULL).forEach { uid ->
                verify(resolver(), row().put("appName", "").put("uid", uid))
            }
            verify(resolver(), row().put("appName", "").apply { remove("uid") })
            verify(resolver(candidate().copy(uid = TEST_UID + 1)), row())
        },
        "dnsIdentityRequiresValidRecordTimeAndKnownInstallationTime" to {
            listOf<Any>(-1L, 0L, BASE_TIME.toString(), BASE_TIME.toDouble(), JSONObject.NULL).forEach { time ->
                verify(resolver(), row().put("time", time))
            }
            verify(resolver(), row().apply { remove("time") })
            listOf(-1L, 0L).forEach { installedAt ->
                verify(resolver(candidate().copy(firstInstalledAt = installedAt)), row())
            }
            verify(resolver(), row().put("time", BASE_TIME - 1))
            verify(resolver(), row().put("time", BASE_TIME), "Exodus")
            verify(resolver(), row().put("time", BASE_TIME + 1), "Exodus")
        },
        "dnsIdentitySkipsOldRecordsWhenUidHasBeenReusedOrReinstalled" to {
            val currentInstallation = candidate().copy(firstInstalledAt = BASE_TIME + 60000)
            val resolver = resolver(currentInstallation)
            verify(resolver, row().put("time", BASE_TIME))
            verify(resolver, row().put("time", currentInstallation.firstInstalledAt - 1))
            verify(resolver, row().put("time", currentInstallation.firstInstalledAt), "Exodus")
        },
        "dnsIdentityRejectsSharedUidsMultipleCandidatesAndInvisibleApps" to {
            verify(resolver(candidate().copy(sharedUid = true)), row())
            val other = candidate().copy(packageName = "example.other", label = "Other")
            verify(DnsAppIdentityResolver { listOf(candidate(), other) }, row())
            verify(DnsAppIdentityResolver { listOf(candidate(), candidate()) }, row())
            verify(DnsAppIdentityResolver { emptyList() }, row())
            verify(DnsAppIdentityResolver { null }, row())
        },
        "dnsIdentityAllowsExactUnknownPackageMarkersButPreservesTheirValues" to {
            val resolver = resolver()
            listOf("", EXODUS_PACKAGE, "no_package_$TEST_UID", "empty_package_name").forEach { packageName ->
                val result = verify(resolver, row().put("packageName", packageName), "Exodus")
                check(result.getString("packageName") == packageName)
            }
            verify(resolver, row().put("packageName", JSONObject.NULL), "Exodus")
            verify(resolver, row().apply { remove("packageName") }, "Exodus")
        },
        "dnsIdentitySkipsConflictingPackagesAndNearMissMarkers" to {
            val identityResolver = resolver()
            listOf("example.other", "no_package_${TEST_UID + 1}", "EMPTY_PACKAGE_NAME", " empty_package_name",
                "empty_package_name ", "no_package_$TEST_UID ", " $EXODUS_PACKAGE").forEach { packageName ->
                verify(identityResolver, row().put("packageName", packageName))
            }
            verify(identityResolver, row().put("packageName", 7))
            verify(resolver(candidate().copy(packageName = "")), row())
            verify(resolver(candidate().copy(packageName = " \t")), row())
            verify(resolver(candidate().copy(packageName = "x".repeat(256))), row())
            verify(resolver(candidate().copy(packageName = "example\u0000")), row())
        },
        "dnsIdentityRejectsInvalidLabelsAndAcceptsExactLengthBoundary" to {
            listOf("", " \t\n", "界".repeat(513), "Exodus\u0000", "Unnamed ($TEST_UID)",
                "未命名（ $TEST_UID ）").forEach { label ->
                verify(resolver(candidate().copy(label = label)), row())
            }
            val maximumLabel = "界".repeat(512)
            verify(resolver(candidate().copy(label = maximumLabel)), row(), maximumLabel)
        },
        "dnsIdentityCachesUidLookupButChecksEveryRecordsInstallationTime" to {
            val calls = mutableMapOf<Int, Int>()
            val resolver = DnsAppIdentityResolver { uid ->
                calls[uid] = calls.getOrDefault(uid, 0) + 1
                listOf(candidate().copy(uid = uid, label = if (uid == TEST_UID) "Exodus" else "Other"))
            }
            verify(resolver, row().put("time", BASE_TIME - 1))
            verify(resolver, row().put("time", BASE_TIME), "Exodus")
            verify(resolver, row().put("time", BASE_TIME + 1), "Exodus")
            verify(resolver, row().put("time", BASE_TIME - 1))
            check(calls[TEST_UID] == 1)
            verify(resolver, row().put("uid", TEST_UID + 1).put("appName", "").put("packageName", ""), "Other")
            check(calls == mapOf(TEST_UID to 1, TEST_UID + 1 to 1))
        },
        "dnsIdentityCachesUnavailableAndFailedLookupsConservatively" to {
            var unavailableCalls = 0
            val unavailable = DnsAppIdentityResolver { unavailableCalls++; null }
            repeat(3) { verify(unavailable, row()) }
            check(unavailableCalls == 1)
            var failedCalls = 0
            val failed = DnsAppIdentityResolver { failedCalls++; throw SecurityException("Synthetic lookup failure") }
            repeat(3) { verify(failed, row()) }
            check(failedCalls == 1)
        },
        "dnsIdentityPreservesEventIdAcrossNameEnrichment" to {
            val databaseName = "dns_identity_test_${UUID.randomUUID()}.db"
            try {
                val store = DnsCaptureStore(context, databaseName)
                val original = row().put("packageName", "empty_package_name")
                val resolved = verify(resolver(), original, "Exodus")
                check(store.eventId(original) == store.eventId(resolved))
                check(DnsCaptureStore(context, databaseName).eventId(resolved) == store.eventId(original))
                check(store.pendingEventCount() == 0)
            } finally {
                context.deleteDatabase(databaseName)
            }
        }
    )

    fun runIdentitySmoke(context: Context) {
        val manager = context.packageManager
        val packageInfo = try {
            manager.getPackageInfo(EXODUS_PACKAGE, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            error("identitySmoke 需要已安裝且可見的 Exodus（exodusmovement.exodus）")
        }
        val applicationInfo = checkNotNull(packageInfo.applicationInfo) { "identitySmoke 無法取得 Exodus 應用資訊" }
        val label = manager.getApplicationLabel(applicationInfo).toString()
        check(applicationInfo.uid > 0 && packageInfo.firstInstallTime > 0) { "identitySmoke 無法確認 Exodus UID 或安裝時間" }
        val source = JSONObject().apply {
            put("uid", applicationInfo.uid)
            put("time", maxOf(System.currentTimeMillis(), packageInfo.firstInstallTime))
            put("appName", "未命名（ ${applicationInfo.uid} ）")
            put("packageName", "empty_package_name")
            put("identitySmokeMarker", "synthetic-only")
        }
        verify(DnsAppIdentityResolver(context), source, label)
    }

    private fun candidate(): InstalledDnsApp = InstalledDnsApp(TEST_UID, EXODUS_PACKAGE, "Exodus", BASE_TIME, false)

    private fun resolver(installedApp: InstalledDnsApp = candidate()): DnsAppIdentityResolver =
        DnsAppIdentityResolver { listOf(installedApp) }

    private fun row(): JSONObject = JSONObject().apply {
        RethinkDnsSchema.columns.forEach { name -> put(name, if (name in RethinkDnsSchema.numericColumns) 0L else "") }
        put("id", 7L)
        put("uid", TEST_UID.toLong())
        put("time", BASE_TIME + 1000)
        put("appName", "未命名（ $TEST_UID ）")
        put("packageName", "no_package_$TEST_UID")
        put("queryStr", "synthetic.example.")
        put("typeName", "A")
        put("ttl", 60L)
        put("responseIps", "192.0.2.1")
        put("response", "Synthetic response \"unchanged\"")
    }

    private fun verify(resolver: DnsAppIdentityResolver, original: JSONObject, expectedLabel: String? = null): JSONObject {
        val before = original.toString()
        val originalKeys = original.keys().asSequence().toSet()
        val resolved = resolver.resolve(original)
        check(resolved !== original) { "DNS 名稱解析必須回傳新物件" }
        check(original.toString() == before) { "DNS 名稱解析修改了原始紀錄" }
        if (expectedLabel == null) {
            check(resolved.toString() == before) { "DNS 名稱解析不應補正這筆紀錄" }
        } else {
            check(resolved.getString("appName") == expectedLabel) { "DNS 名稱補正結果不符" }
            check(resolved.keys().asSequence().toSet() == originalKeys + "appName") { "DNS 名稱解析修改了其他欄位集合" }
            originalKeys.filter { it != "appName" }.forEach { name ->
                check(resolved.get(name).toString() == original.get(name).toString()) { "DNS 名稱解析修改了其他欄位：$name" }
                check(resolved.isNull(name) == original.isNull(name)) { "DNS 名稱解析修改了欄位 null 狀態：$name" }
            }
        }
        return resolved
    }
}
