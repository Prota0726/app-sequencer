package com.tawheedxd.appsequencer

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import java.time.Instant
import java.time.ZoneId

class CoreTests : Instrumentation() {
    private var launchSmoke = false
    private var identitySmoke = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        launchSmoke = arguments?.getString("launchSmoke") == "true"
        identitySmoke = arguments?.getString("identitySmoke") == "true"
        start()
    }

    override fun onStart() {
        val zone = ZoneId.of("Asia/Taipei")
        val tests = listOf<Pair<String, () -> Unit>>(
            "sameMinuteMovesToTomorrow" to {
                val now = Instant.parse("2026-11-27T02:00:00Z").toEpochMilli()
                check(ScheduleTime.next(10, 0, now, zone) == Instant.parse("2026-11-28T02:00:00Z").toEpochMilli())
                check(ScheduleTime.next(10, 1, now, zone) == now + 60000)
            },
            "midnightAndMonthBoundary" to {
                val now = Instant.parse("2026-12-31T15:59:59Z").toEpochMilli()
                check(ScheduleTime.next(0, 0, now, zone) == now + 1000)
            },
            "daylightSavingUsesLocalCalendar" to {
                val newYork = ZoneId.of("America/New_York")
                val now = Instant.parse("2026-03-07T15:00:00Z").toEpochMilli()
                check(ScheduleTime.next(10, 0, now, newYork) - now == 23 * 3600000L)
            },
            "lastAppDoesNotAddWaitingTime" to {
                val sequence = Sequence(listOf(LaunchStep("one", "One", 30), LaunchStep("two", "Two", 3600)), 10, 0)
                check(sequence.durationSeconds() == 30L)
                check(sequence.problem() == null)
                check(sequence.copy(steps = sequence.steps.take(1)).durationSeconds() == 0L)
            },
            "invalidInputsRejected" to {
                check(Sequence(emptyList(), 10, 0).problem() != null)
                check(Sequence(listOf(LaunchStep("one", "One", 0)), 10, 0).problem() != null)
                check(Sequence(listOf(LaunchStep("one", "One", 3601)), 10, 0).problem() != null)
                check(Sequence(listOf(LaunchStep("one", "One")), 24, 0).problem() != null)
                check(Sequence.decode("not json") == null)
            },
            "appSearchMatchesPartialNamesAndPackages" to {
                val apps = listOf(
                    LaunchStep("com.maicoin.max", "MAX"),
                    LaunchStep("com.hoyabit.cex", "HOYA BIT"),
                    LaunchStep("io.zonewallet", "ZONE Wallet"),
                    LaunchStep("example.clock", "我的時鐘")
                )
                check(AppCatalog.search(apps, "ax") == listOf(apps[0]))
                check(AppCatalog.search(apps, "  ｍＡｘ　") == listOf(apps[0]))
                check(AppCatalog.search(apps, "hoyabit") == listOf(apps[1]))
                check(AppCatalog.search(apps, "WALLET") == listOf(apps[2]))
                check(AppCatalog.search(apps, "時鐘") == listOf(apps[3]))
                check(AppCatalog.search(apps, "maicoin") == listOf(apps[0]))
            },
            "appSearchPreservesOrderAndHandlesEmptyResults" to {
                val apps = listOf(LaunchStep("one", "Wallet One", 45), LaunchStep("two", "Wallet Two", 90))
                check(AppCatalog.search(apps, "wallet") == apps)
                check(AppCatalog.search(apps, "two") == listOf(apps[1]))
                check(AppCatalog.search(apps, "missing").isEmpty())
                check(AppCatalog.search(apps, "") == apps)
                check(AppCatalog.search(apps, " \n　") == apps)
                check(AppCatalog.search(emptyList(), "max").isEmpty())
            },
            "draftDoesNotModifyArmedSchedule" to {
                val name = "sequence_test"
                targetContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                try {
                    val store = SequenceStore(targetContext, name)
                    val original = Sequence(listOf(LaunchStep("one", "名稱含引號\"", 30), LaunchStep("two", "Two", 15)), 12, 30, true)
                    check(Sequence.decode(original.encode()) == original)
                    val schedule = ScheduledSequence(original, 99999)
                    store.saveSchedule(schedule)
                    store.saveDraft(original.copy(steps = original.steps.reversed()))
                    check(SequenceStore(targetContext, name).scheduled() == schedule)
                    check(store.draft().steps.first().packageName == "two")
                    store.saveSchedule(null)
                    check(store.scheduled() == null)
                    check(store.draft().steps.size == 2)
                } finally { targetContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit() }
            }
        ) + PlanTests.tests(targetContext) + UsageLogTests.tests(targetContext) + DnsCaptureTests.tests(targetContext) +
            DnsAppIdentityTests.tests(targetContext) + ManualDnsSessionTests.tests(targetContext) + DnsProtocolTests.tests() + (if (launchSmoke) listOf(
            "realLaunchRecordsUsageWithoutChangingSchedule" to { LaunchSmokeTests.run(this) }
        ) else emptyList()) + (if (identitySmoke) listOf(
            "dnsIdentitySmokeResolvesInstalledExodusWithoutLaunchingIt" to { DnsAppIdentityTests.runIdentitySmoke(targetContext) }
        ) else emptyList())
        var failures = 0
        tests.forEachIndexed { index, (name, test) ->
            val result = Bundle().apply {
                putString("id", "InstrumentationTestRunner")
                putString("class", this@CoreTests.javaClass.name)
                putString("test", name)
                putInt("numtests", tests.size)
                putInt("current", index + 1)
            }
            sendStatus(1, result)
            try { test(); sendStatus(0, result) }
            catch (failure: Throwable) { failures++; result.putString("stack", failure.stackTraceToString()); sendStatus(-2, result) }
        }
        finish(Activity.RESULT_OK, Bundle().apply {
            putString("stream", "Tests: ${tests.size}, failures: $failures\n")
            putInt("failures", failures)
        })
    }
}
