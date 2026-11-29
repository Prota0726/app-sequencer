package com.tawheedxd.appsequencer

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import java.util.UUID

object PlanTests {
    private const val BASE_TIME = 2524608000000L

    fun tests(context: Context): List<Pair<String, () -> Unit>> = listOf(
        "plansMigrateLegacyDraftAndArmedSnapshotSeparately" to {
            val draft = sequence("draft", 8, 15)
            val armed = ScheduledSequence(sequence("armed", 20, 45).copy(daily = true), BASE_TIME, "legacy-token-verbatim")
            withStore(context, seed = { preferences ->
                check(preferences.edit().putString("draft", draft.encode())
                    .putString("scheduled", armed.sequence.encode()).putLong("at", armed.at)
                    .putString("token", armed.token).putString("log", "synthetic migration log").commit())
            }) { store, name ->
                val migrated = store.plans().single()
                check(migrated.name == "預設計畫")
                check(UUID.fromString(migrated.id).toString() == migrated.id)
                check(migrated.draft == draft && migrated.schedule == armed)
                check(store.selectedPlan() == migrated)
                check(store.draft() == draft && store.scheduled() == armed)
                check(store.nextScheduled() == armed)
                val reopened = SequenceStore(context, name)
                check(reopened.plans() == listOf(migrated) && reopened.selectedPlan() == migrated)
                check(reopened.logs() == listOf("synthetic migration log"))
                reopened.saveDraft(draft.copy(hour = 9))
                check(SequenceStore(context, name).scheduled() == armed)
            }
        },
        "plansMigrateLegacyDraftWithoutCreatingSchedule" to {
            val draft = sequence("legacy", 6, 30)
            withStore(context, seed = { preferences ->
                check(preferences.edit().putString("draft", draft.encode()).commit())
            }) { store, name ->
                val plan = store.plans().single()
                check(plan.draft == draft && plan.schedule == null)
                check(store.scheduled() == null && store.nextScheduled() == null)
                check(SequenceStore(context, name).selectedPlan() == plan)
            }
        },
        "plansFreshPreferencesCreateOnePersistentDefault" to {
            withStore(context) { store, name ->
                val plan = store.plans().single()
                check(plan.name == "預設計畫" && plan.draft.problem() == null && plan.schedule == null)
                check(store.selectedPlan() == plan && store.nextScheduled() == null)
                check(SequenceStore(context, name).plans() == listOf(plan))
            }
        },
        "plansKeepDraftsAndArmedSnapshotsIndependent" to {
            withStore(context) { store, name ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 10, 30))
                val firstDraft = sequence("first", 9, 15)
                val secondDraft = sequence("second-edited", 11, 45)
                val firstSchedule = ScheduledSequence(firstDraft, BASE_TIME, "first-token")
                val secondSchedule = ScheduledSequence(second.draft, BASE_TIME + 60000, "second-token")
                store.saveDraft(firstDraft, first.id)
                store.saveSchedule(firstSchedule, first.id)
                store.saveSchedule(secondSchedule, second.id)
                store.saveDraft(secondDraft, second.id)
                store.saveDraft(firstDraft.copy(steps = firstDraft.steps.reversed()), first.id)
                val reopened = SequenceStore(context, name)
                check(reopened.draft(first.id).steps == firstDraft.steps.reversed())
                check(reopened.draft(second.id) == secondDraft)
                check(reopened.scheduled(first.id) == firstSchedule)
                check(reopened.scheduled(second.id) == secondSchedule)
                store.saveSchedule(null, first.id)
                check(store.scheduled(first.id) == null && store.scheduled(second.id) == secondSchedule)
                check(store.draft(second.id) == secondDraft)
            }
        },
        "plansSelectionOnlyChangesDefaultMethodTarget" to {
            withStore(context) { store, name ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 12, 0))
                val firstSchedule = ScheduledSequence(sequence("armed-first", 8, 0), BASE_TIME, "first-token")
                val secondSchedule = ScheduledSequence(sequence("armed-second", 12, 0), BASE_TIME + 60000, "second-token")
                store.selectPlan(first.id)
                store.saveSchedule(firstSchedule)
                store.saveDraft(sequence("edited-first", 9, 0))
                store.selectPlan(second.id)
                check(store.selectedPlan().id == second.id && store.draft() == second.draft)
                check(store.scheduled() == null && store.scheduled(first.id) == firstSchedule)
                store.saveSchedule(secondSchedule)
                store.saveDraft(sequence("edited-second", 13, 0))
                check(store.scheduled() == secondSchedule && store.scheduled(first.id) == firstSchedule)
                check(store.draft(first.id) == sequence("edited-first", 9, 0))
                val beforeSwitch = store.plans()
                store.selectPlan(first.id)
                check(store.plans() == beforeSwitch && store.scheduled() == firstSchedule)
                check(SequenceStore(context, name).selectedPlan().id == first.id)
            }
        },
        "plansCopyDraftWithoutArmingOrSharingChanges" to {
            withStore(context) { store, _ ->
                val original = store.selectedPlan()
                val originalDraft = sequence("original", 7, 5).copy(daily = true)
                val originalSchedule = ScheduledSequence(originalDraft, BASE_TIME, "original-token")
                store.saveDraft(originalDraft, original.id)
                store.saveSchedule(originalSchedule, original.id)
                val copied = store.createPlan("Copied", store.draft(original.id))
                check(copied.id != original.id && copied.draft == originalDraft && copied.schedule == null)
                check(store.scheduled(copied.id) == null)
                store.saveDraft(copied.draft.copy(hour = 18, daily = false), copied.id)
                check(store.draft(original.id) == originalDraft && store.scheduled(original.id) == originalSchedule)
                check(store.scheduled(copied.id) == null)
            }
        },
        "plansRenamePreservesOtherPlansSelectionAndSchedules" to {
            withStore(context) { store, name ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 14, 0))
                val armed = ScheduledSequence(second.draft, BASE_TIME, "rename-token")
                store.saveSchedule(armed, second.id)
                store.selectPlan(first.id)
                store.renamePlan(second.id, "  重新命名 \"計畫\"  ")
                val renamed = store.plans().single { it.id == second.id }
                check(renamed == second.copy(name = "重新命名 \"計畫\"", schedule = armed))
                check(store.selectedPlan() == first)
                check(store.plans().single { it.id == first.id } == first)
                check(SequenceStore(context, name).plans() == store.plans())
            }
        },
        "plansDeleteOnlyChosenPlanAndChooseRemainingSelection" to {
            withStore(context) { store, name ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 15, 0))
                val third = store.createPlan("Third", sequence("third", 16, 0))
                val firstSchedule = ScheduledSequence(first.draft, BASE_TIME, "first-token")
                val thirdSchedule = ScheduledSequence(third.draft, BASE_TIME + 60000, "third-token")
                store.saveSchedule(firstSchedule, first.id)
                store.saveSchedule(thirdSchedule, third.id)
                store.selectPlan(third.id)
                store.deletePlan(second.id)
                check(store.selectedPlan().id == third.id && store.plans().map { it.id } == listOf(first.id, third.id))
                check(store.scheduled(first.id) == firstSchedule && store.scheduled(third.id) == thirdSchedule)
                store.deletePlan(third.id)
                check(store.selectedPlan().id == first.id && store.plans().size == 1)
                check(store.scheduled() == firstSchedule && store.nextScheduled() == firstSchedule)
                check(SequenceStore(context, name).plans() == store.plans())
                val remaining = store.plans()
                check(runCatching { store.deletePlan(first.id) }.isFailure)
                check(store.plans() == remaining)
            }
        },
        "plansNextScheduleUsesEarliestAcrossAllSelections" to {
            withStore(context) { store, _ ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 17, 0))
                val third = store.createPlan("Third", sequence("third", 18, 0))
                val firstSchedule = ScheduledSequence(first.draft, BASE_TIME + 120000, "first-token")
                val secondSchedule = ScheduledSequence(second.draft, BASE_TIME, "second-token")
                val thirdSchedule = ScheduledSequence(third.draft, BASE_TIME + 60000, "third-token")
                store.saveSchedule(firstSchedule, first.id)
                store.saveSchedule(secondSchedule, second.id)
                store.saveSchedule(thirdSchedule, third.id)
                listOf(first.id, second.id, third.id).forEach { planId ->
                    store.selectPlan(planId)
                    check(store.nextScheduled() == secondSchedule)
                }
                store.saveSchedule(null, second.id)
                check(store.nextScheduled() == thirdSchedule)
                store.deletePlan(third.id)
                check(store.nextScheduled() == firstSchedule)
                store.saveSchedule(null, first.id)
                check(store.nextScheduled() == null)
            }
        },
        "plansNextScheduleSkipsExpiredPlansAndIncludesThreshold" to {
            withStore(context) { store, _ ->
                val first = store.selectedPlan()
                val second = store.createPlan("Future", sequence("future", 17, 0))
                val disabled = store.createPlan("Disabled", sequence("disabled", 18, 0))
                val expiredSchedule = ScheduledSequence(first.draft, BASE_TIME - 1, "expired-token")
                val futureSchedule = ScheduledSequence(second.draft, BASE_TIME + 60000, "future-token")
                store.saveSchedule(expiredSchedule, first.id)
                store.saveSchedule(futureSchedule, second.id)
                store.selectPlan(disabled.id)
                check(store.scheduled() == null)
                check(store.nextScheduled() == expiredSchedule)
                check(store.nextScheduled(notBefore = BASE_TIME) == futureSchedule)
                check(store.nextScheduled(notBefore = futureSchedule.at) == futureSchedule)
                check(store.nextScheduled(notBefore = futureSchedule.at + 1) == null)
                check(store.scheduled(first.id) == expiredSchedule && store.scheduled(second.id) == futureSchedule)
            }
        },
        "plansReceiverIsolatesExpiredStaleUnknownAndEarlyTokens" to {
            withStore(context) { store, preferenceName ->
                val isolatedContext = object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this
                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                        super.getSharedPreferences(if (name == "app_sequences") preferenceName else name, mode)
                }
                val first = store.selectedPlan()
                val second = store.createPlan("Future", sequence("future", 17, 0))
                val now = System.currentTimeMillis()
                val expiredSchedule = ScheduledSequence(first.draft.copy(daily = false), now - 600000, UUID.randomUUID().toString())
                val futureSchedule = ScheduledSequence(second.draft.copy(daily = false), now + 3600000, UUID.randomUUID().toString())
                store.saveSchedule(expiredSchedule, first.id)
                store.saveSchedule(futureSchedule, second.id)
                store.selectPlan(second.id)
                val receiver = ScheduleReceiver()
                fun deliver(token: String) {
                    receiver.onReceive(isolatedContext, Intent().setData(Uri.parse("appsequencer://schedule/$token")))
                }
                deliver(expiredSchedule.token)
                check(store.scheduled(first.id) == null && store.scheduled(second.id) == futureSchedule)
                check(store.draft(first.id) == first.draft && store.selectedPlan().id == second.id)
                val expected = store.plans()
                val existingLogs = store.logs()
                listOf(expiredSchedule.token, UUID.randomUUID().toString(), futureSchedule.token).forEach { token ->
                    deliver(token)
                    check(store.plans() == expected && store.selectedPlan().id == second.id)
                    check(store.logs() == existingLogs)
                }
                receiver.onReceive(isolatedContext, Intent())
                check(store.plans() == expected && store.selectedPlan().id == second.id)
            }
        },
        "plansJsonRoundTripPreservesEveryPlanAndSelection" to {
            withStore(context) { store, name ->
                val first = store.selectedPlan()
                val specialDraft = Sequence(listOf(LaunchStep("example.quoted", "名稱含引號\"與換行\n及\\反斜線", 41)), 23, 59, true)
                store.saveDraft(specialDraft, first.id)
                store.renamePlan(first.id, "計畫 \"甲\" \\ 測試")
                val second = store.createPlan("計畫乙", sequence("second", 0, 0))
                store.saveSchedule(ScheduledSequence(specialDraft.copy(hour = 1), BASE_TIME, "quoted-token"), first.id)
                store.saveSchedule(ScheduledSequence(second.draft, BASE_TIME + 60000, "second-token"), second.id)
                store.selectPlan(second.id)
                val expected = store.plans()
                repeat(3) {
                    val reopened = SequenceStore(context, name)
                    check(reopened.plans() == expected && reopened.selectedPlan().id == second.id)
                    check(reopened.draft(first.id) == specialDraft)
                }
            }
        },
        "plansNameValidationIsAtomicAndTrimsValidNames" to {
            withStore(context) { store, _ ->
                val first = store.selectedPlan()
                val initial = store.plans()
                listOf("", " \t\n ", "界".repeat(41), "name\u0000", "two\nlines", "two\rlines").forEach { invalid ->
                    check(runCatching { store.createPlan(invalid, first.draft) }.isFailure)
                    check(runCatching { store.renamePlan(first.id, invalid) }.isFailure)
                    check(store.plans() == initial && store.selectedPlan().id == first.id)
                }
                val maximumName = "界".repeat(40)
                val created = store.createPlan("  $maximumName \t", first.draft)
                check(created.name == maximumName)
                store.renamePlan(created.id, "  短名稱  ")
                check(store.plans().single { it.id == created.id }.name == "短名稱")
            }
        },
        "plansLimitRejectsTwentyFirstWithoutChangingStoredPlans" to {
            withStore(context) { store, name ->
                val original = store.selectedPlan()
                repeat(19) { index -> store.createPlan("Plan ${index + 2}", sequence("plan$index", index, 0)) }
                val expected = store.plans()
                val selectedId = store.selectedPlan().id
                check(expected.size == 20 && expected.map { it.id }.distinct().size == 20)
                check(runCatching { store.createPlan("Too many", original.draft) }.isFailure)
                check(store.plans() == expected && store.selectedPlan().id == selectedId)
                check(SequenceStore(context, name).plans() == expected)
                store.deletePlan(expected.last().id)
                val replacement = store.createPlan("Replacement", original.draft)
                check(store.plans().size == 20 && replacement.schedule == null)
            }
        },
        "plansScheduleTokensCannotBeSharedAcrossPlans" to {
            withStore(context) { store, _ ->
                val first = store.selectedPlan()
                val second = store.createPlan("Second", sequence("second", 19, 0))
                val schedule = ScheduledSequence(first.draft, BASE_TIME, "shared-token")
                store.saveSchedule(schedule, first.id)
                store.saveSchedule(schedule, first.id)
                val expected = store.plans()
                check(runCatching { store.saveSchedule(schedule.copy(sequence = second.draft), second.id) }.isFailure)
                check(store.plans() == expected)
                store.saveSchedule(null, first.id)
                store.saveSchedule(schedule.copy(sequence = second.draft), second.id)
                check(store.scheduled(first.id) == null && store.scheduled(second.id)?.token == schedule.token)
            }
        },
        "plansSeparateStoreInstancesPreserveEachOthersUpdates" to {
            withStore(context) { store, name ->
                val other = SequenceStore(context, name)
                val first = store.selectedPlan()
                check(other.selectedPlan() == first)
                val second = store.createPlan("Second", sequence("second", 20, 0))
                val third = other.createPlan("Third", sequence("third", 21, 0))
                store.saveDraft(sequence("edited-first", 5, 0), first.id)
                other.renamePlan(second.id, "Renamed second")
                store.selectPlan(third.id)
                val schedule = ScheduledSequence(third.draft, BASE_TIME, "third-token")
                other.saveSchedule(schedule)
                check(store.plans().map { it.id } == listOf(first.id, second.id, third.id))
                check(store.draft(first.id) == sequence("edited-first", 5, 0))
                check(store.plans().single { it.id == second.id }.name == "Renamed second")
                check(store.selectedPlan().id == third.id && store.scheduled(third.id) == schedule)
                check(other.plans() == store.plans())
            }
        },
        "plansUnknownIdentifiersCannotMutateSelectionOrOtherPlans" to {
            withStore(context) { store, _ ->
                val unknownId = UUID.randomUUID().toString()
                val expected = store.plans()
                val selected = store.selectedPlan()
                val schedule = ScheduledSequence(selected.draft, BASE_TIME, "unchanged-token")
                val invalidOperations: List<() -> Unit> = listOf(
                    { store.selectPlan(unknownId) },
                    { store.renamePlan(unknownId, "Unknown") },
                    { store.deletePlan(unknownId) },
                    { store.draft(unknownId) },
                    { store.scheduled(unknownId) },
                    { store.saveDraft(selected.draft, unknownId) },
                    { store.saveSchedule(schedule, unknownId) },
                    { store.saveSchedule(null, unknownId) }
                )
                invalidOperations.forEach { operation ->
                    check(runCatching(operation).isFailure)
                    check(store.plans() == expected && store.selectedPlan() == selected)
                }
            }
        }
    )

    private fun sequence(prefix: String, hour: Int, minute: Int): Sequence = Sequence(listOf(
        LaunchStep("example.$prefix.first", "$prefix 第一個", 30),
        LaunchStep("example.$prefix.second", "$prefix 第二個", 45)
    ), hour, minute)

    private fun withStore(context: Context, seed: (SharedPreferences) -> Unit = {}, action: (SequenceStore, String) -> Unit) {
        val name = "sequence_plans_test_${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            seed(preferences)
            action(SequenceStore(context, name), name)
        } finally {
            preferences.edit().clear().commit()
            context.deleteSharedPreferences(name)
        }
    }
}
