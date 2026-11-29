package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.auth.AppLockCredentialStore
import com.example.auth.AppSession
import com.example.data.AiCallCenterPrefsStore
import com.example.data.AiCallRecord
import com.example.data.AiCallScheduleConfig
import com.example.data.AiCallStatus
import com.example.data.CloudAutoSyncRepository
import com.example.data.CloudSyncPrefsStore
import com.example.data.LocalTransactionStore
import com.example.data.MemberStore
import com.example.data.MemberTakaJomaStore
import com.example.data.MonthlySalesStore
import com.example.data.OnlinePaymentStore
import com.example.model.AccountType
import com.example.model.HisabTransaction
import com.example.model.MonthlySalesRecord
import com.example.model.PaymentChannel
import com.example.model.TxType
import com.example.ui.LocalHisabViewModel
import com.google.firebase.Timestamp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PersistenceRepairTest {

    private lateinit var context: Context
    private val mainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(mainDispatcher)
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun localTransactionStore_preservesOwnerScopeUpdatedAtAndRecoversFromVault() {
        val store = LocalTransactionStore(context)
        val created = Timestamp(1_760_000_100L, 250_000_000)
        val updated = Timestamp(1_760_000_500L, 500_000_000)

        val items = listOf(
            HisabTransaction(
                id = "tx_admin_1",
                userId = LocalTransactionStore.LOCAL_USER_ID,
                type = TxType.INCOME.wireValue,
                amount = 1500.0,
                category = "Deposit",
                note = "Admin entry",
                date = "2026-11-28",
                account = AccountType.BANK.wireValue,
                createdAt = created,
                updatedAt = updated
            ),
            HisabTransaction(
                id = "tx_member_1",
                userId = "member_m99",
                type = TxType.INCOME.wireValue,
                amount = 900.0,
                category = "Online Payment (bKash)",
                note = "Member bKash",
                date = "2026-11-28",
                account = AccountType.MOBILE_BANK.wireValue,
                createdAt = created,
                updatedAt = updated
            )
        )

        assertTrue(store.saveAllVerified(items))

        val loadedDirect = LocalTransactionStore(context).loadAll()
        assertEquals(2, loadedDirect.size)
        val memberTx = loadedDirect.first { it.id == "tx_member_1" }
        assertEquals("member_m99", memberTx.userId)
        assertEquals(updated.seconds, memberTx.updatedAt?.seconds)
        assertEquals(AccountType.MOBILE_BANK, memberTx.resolvedAccount)

        // Simulate SharedPreferences wipe and confirm automatic recovery from DurableLocalVault
        context.getSharedPreferences("hisab_local_transactions_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val recovered = LocalTransactionStore(context).loadAll()
        assertEquals(2, recovered.size)
        assertEquals("member_m99", recovered.first { it.id == "tx_member_1" }.userId)
        assertEquals(1500.0, recovered.first { it.id == "tx_admin_1" }.amount, 0.001)
    }

    @Test
    fun appLockCredentialStore_andAiCallCenterStore_recoverFromVaultAfterPrefsWipe() {
        val credStore = AppLockCredentialStore(context)
        assertTrue(credStore.login("rafiqul", "rafiqul"))
        val changed = credStore.changePassword("rafiqul", "newPass123", "admin_rafiqul")
        assertTrue(changed.isSuccess)
        credStore.loginAsMember("member_42")

        val aiStore = AiCallCenterPrefsStore(context)
        val customConfig = AiCallScheduleConfig(
            autoCallMondayEnabled = true,
            enabledDays = setOf(Calendar.MONDAY, Calendar.THURSDAY),
            scheduledHour = 14,
            scheduledMinute = 30,
            autoVoiceGreeting = false,
            alsoDialPhoneNumber = true
        )
        aiStore.saveConfig(customConfig)
        val nowMs = System.currentTimeMillis()
        aiStore.upsertCallRecord(
            AiCallRecord(
                memberId = "member_42",
                memberName = "Karim",
                phone = "01711111111",
                duesAmount = 5000.0,
                status = AiCallStatus.CALLED,
                updatedAtMs = nowMs,
                scriptPreview = "Dues reminder"
            ),
            nowMs = nowMs
        )

        // Wipe SharedPreferences for both stores
        context.getSharedPreferences("hisab_app_auth_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences("ai_call_center_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()

        val recoveredCredStore = AppLockCredentialStore(context)
        assertEquals("admin_rafiqul", recoveredCredStore.getLoginId())
        assertTrue(recoveredCredStore.verifyCredentials("admin_rafiqul", "newPass123"))
        assertFalse(recoveredCredStore.isUsingDefaultPassword())
        assertEquals(AppSession.MemberUser("member_42"), recoveredCredStore.getActiveSession())

        val recoveredAiStore = AiCallCenterPrefsStore(context)
        val loadedConfig = recoveredAiStore.loadConfig()
        assertEquals(setOf(Calendar.MONDAY, Calendar.THURSDAY), loadedConfig.enabledDays)
        assertEquals(14, loadedConfig.scheduledHour)
        assertEquals(30, loadedConfig.scheduledMinute)
        assertFalse(loadedConfig.autoVoiceGreeting)
        assertTrue(loadedConfig.alsoDialPhoneNumber)

        val loadedRecords = recoveredAiStore.loadCallRecordsForCurrentCycle(nowMs = nowMs)
        assertEquals(AiCallStatus.CALLED, loadedRecords["member_42"]?.status)
        assertEquals(5000.0, loadedRecords["member_42"]?.duesAmount ?: 0.0, 0.001)
    }

    @Test
    fun onlinePaymentStore_defaultsToAdminScopeSharedAcrossInstances() {
        val adminStore = OnlinePaymentStore(context)
        val updated = adminStore.load().copy(
            isOnlinePaymentEnabled = true,
            accounts = adminStore.load().accounts.map {
                if (it.channel == PaymentChannel.BKASH) {
                    it.copy(accountNumber = "01700001111", accountType = "Agent", isEnabled = true)
                } else {
                    it
                }
            }
        )
        assertTrue(adminStore.saveVerified(updated))

        // Member portal also opens OnlinePaymentStore(context) with default ADMIN_SCOPE
        val memberSideRead = OnlinePaymentStore(context).load()
        val bkash = memberSideRead.accounts.first { it.channel == PaymentChannel.BKASH }
        assertEquals("01700001111", bkash.accountNumber)
        assertEquals("Agent", bkash.accountType)
        assertTrue(bkash.isEnabled)
    }

    @Test
    fun localHisabViewModel_persistsAllFormsReportsErrorsAndTracksPendingCloudSync() {
        val localStore = LocalTransactionStore(context)
        val memberStore = MemberStore(context)
        val paymentStore = OnlinePaymentStore(context)
        val takaStore = MemberTakaJomaStore(context)
        val salesStore = MonthlySalesStore(context)
        val syncPrefs = CloudSyncPrefsStore(context)

        val vm = LocalHisabViewModel(
            localStore = localStore,
            memberStore = memberStore,
            onlinePaymentStore = paymentStore,
            takaJomaStore = takaStore,
            monthlySalesStore = salesStore,
            cloudSyncPrefs = syncPrefs
        )

        // 1. Save member & check duplicate code error handling
        var memberSaveOk = false
        vm.saveMember(
            editingId = null,
            name = "Jamal Uddin",
            designation = "MPO",
            phone = "01712345678",
            depot = "Rangpur",
            isActive = true,
            code = "M-101",
            area = "Sadar"
        ) { memberSaveOk = it }
        assertTrue(memberSaveOk)
        assertNull(vm.controls.value.lastSaveError)

        var duplicateCodeOk = true
        vm.saveMember(
            editingId = null,
            name = "Duplicate Person",
            designation = "MPO",
            phone = "",
            depot = "Rangpur",
            isActive = true,
            code = "m-101",
            area = "Pirganj"
        ) { duplicateCodeOk = it }
        assertFalse(duplicateCodeOk)
        assertNotNull(vm.controls.value.lastSaveError)

        val savedMember = vm.members.value.single()
        vm.toggleMemberActive(savedMember.id, false)
        assertFalse(vm.members.value.single().isActive)

        // 2. Record online payments and confirm BKASH/NAGAD -> MOBILE_BANK and BANK -> BANK
        var bkashOk = false
        vm.recordOnlinePaymentTransaction(
            channel = PaymentChannel.BKASH,
            type = TxType.INCOME,
            amount = 2400.0,
            note = "Slip 12"
        ) { bkashOk = it }
        assertTrue(bkashOk)

        var bankOk = false
        vm.recordOnlinePaymentTransaction(
            channel = PaymentChannel.BANK,
            type = TxType.INCOME,
            amount = 6000.0,
            note = "Sonali"
        ) { bankOk = it }
        assertTrue(bankOk)

        // 3. Submit MemberTakaJoma & verify duplicate slip rejection
        var depositOk = false
        vm.submitMemberTakaJoma(
            submissionId = "sub_1",
            memberId = savedMember.id,
            name = savedMember.name,
            code = savedMember.code,
            depot = savedMember.depot,
            bankName = "bKash",
            amount = 3500.0,
            date = "2026-11-28",
            note = "",
            photoPath = "",
            slipHash = "hash_abc_123",
            designation = savedMember.designation,
            area = savedMember.area
        ) { depositOk = it }
        assertTrue(depositOk)

        var dupDepositOk = true
        vm.submitMemberTakaJoma(
            submissionId = "sub_2",
            memberId = savedMember.id,
            name = savedMember.name,
            code = savedMember.code,
            depot = savedMember.depot,
            bankName = "bKash",
            amount = 3500.0,
            date = "2026-11-28",
            note = "",
            photoPath = "",
            slipHash = "hash_abc_123",
            designation = savedMember.designation,
            area = savedMember.area
        ) { dupDepositOk = it }
        assertFalse(dupDepositOk)
        assertNotNull(vm.controls.value.lastSaveError)

        // 4. Upload and save monthly sales
        var uploadOk = false
        vm.uploadMonthlySales(
            yearMonth = "2026-11",
            records = listOf(
                MonthlySalesRecord(
                    id = "s_1",
                    yearMonth = "2026-11",
                    code = "M-101",
                    name = "Jamal Uddin",
                    tpSales = 10000.0,
                    tpPlusVat = 11500.0
                )
            ),
            replaceMonth = true
        ) { uploadOk = it }
        assertTrue(uploadOk)

        // 5. Re-open a fresh ViewModel (simulating app restart) and assert all saved entities exist
        val restartedVm = LocalHisabViewModel(
            localStore = LocalTransactionStore(context),
            memberStore = MemberStore(context),
            onlinePaymentStore = OnlinePaymentStore(context),
            takaJomaStore = MemberTakaJomaStore(context),
            monthlySalesStore = MonthlySalesStore(context),
            cloudSyncPrefs = CloudSyncPrefsStore(context)
        )
        assertEquals(1, restartedVm.members.value.size)
        assertFalse(restartedVm.members.value.single().isActive)
        // 2 online payment tx + 1 auto-approved admin deposit tx = 3
        assertEquals(3, restartedVm.transactions.value.size)
        val bkashTx = restartedVm.transactions.value.first { it.note == "Slip 12" }
        assertEquals(AccountType.MOBILE_BANK, bkashTx.resolvedAccount)
        val bankTx = restartedVm.transactions.value.first { it.note == "Sonali" }
        assertEquals(AccountType.BANK, bankTx.resolvedAccount)
        assertEquals(1, restartedVm.takaJomaList.value.size)
        assertEquals(1, restartedVm.monthlySales.value.size)
        assertTrue(syncPrefs.getPendingMutationCount() > 0)

        // 6. Attempting to delete Admin/Member entries, deposits, sales, or members leaves all saved intact
        restartedVm.deleteTransaction(bkashTx)
        restartedVm.deleteMemberTakaJoma(restartedVm.takaJomaList.value.single())
        restartedVm.deleteMonthlySalesRecord(restartedVm.monthlySales.value.single().id)
        restartedVm.clearMonthlySales("2026-11")
        restartedVm.deleteMember(restartedVm.members.value.single())

        assertEquals(3, restartedVm.transactions.value.size)
        assertEquals(1, restartedVm.takaJomaList.value.size)
        assertEquals(1, restartedVm.monthlySales.value.size)
        assertEquals(1, restartedVm.members.value.size)
        assertTrue(
            CloudSyncPrefsStore(context)
                .getPendingDeletes(CloudAutoSyncRepository.COL_TRANSACTIONS)
                .isEmpty()
        )
        assertTrue(
            CloudSyncPrefsStore(context)
                .getPendingDeletes(CloudAutoSyncRepository.COL_TAKA_JOMA)
                .isEmpty()
        )

        // 7. Uploading additional sales for the same month preserves prior sales entries even if replaceMonth=true
        var secondUploadOk = false
        restartedVm.uploadMonthlySales(
            yearMonth = "2026-11",
            records = listOf(
                MonthlySalesRecord(
                    id = "s_2",
                    yearMonth = "2026-11",
                    code = "M-102",
                    name = "Second Member",
                    tpSales = 4000.0,
                    tpPlusVat = 4600.0
                )
            ),
            replaceMonth = true
        ) { secondUploadOk = it }
        assertTrue(secondUploadOk)
        assertEquals(2, restartedVm.monthlySales.value.size)
        assertTrue(restartedVm.monthlySales.value.any { it.id == "s_1" })
        assertTrue(restartedVm.monthlySales.value.any { it.id == "s_2" })

        // 8. Full restore even with mergeWithExistingLocal=false preserves all existing local Admin & Member entries
        val incomingBackupJson = com.example.data.BackupExporter.buildFullAppBackupJson(
            transactions = listOf(
                HisabTransaction(
                    id = "restored_tx_99",
                    userId = LocalTransactionStore.LOCAL_USER_ID,
                    type = TxType.INCOME.wireValue,
                    amount = 777.0,
                    category = "Deposit",
                    note = "Backup Restore Entry",
                    date = "2026-11-28",
                    account = AccountType.CASH.wireValue
                )
            ),
            members = emptyList(),
            memberTakaJoma = emptyList(),
            monthlySales = emptyList(),
            onlinePaymentConfig = com.example.model.OnlinePaymentConfig(),
            memberAppDownloadUrl = ""
        )
        assertTrue(
            restartedVm.restoreFromJson(
                jsonText = incomingBackupJson,
                triggerAutoBackup = false,
                mergeWithExistingLocal = false
            )
        )
        assertEquals(4, restartedVm.transactions.value.size)
        assertTrue(restartedVm.transactions.value.any { it.id == "restored_tx_99" })
        assertTrue(restartedVm.transactions.value.any { it.id == bkashTx.id })
        assertEquals(1, restartedVm.takaJomaList.value.size)
        assertEquals(2, restartedVm.monthlySales.value.size)
        assertEquals(1, restartedVm.members.value.size)
    }

    @Test
    fun mergeRemoteAndLocal_neverDeletesAdminOrMemberEntriesEvenWhenMissingRemotely() {
        val localOnly = HisabTransaction(
            id = "local_unsynced",
            userId = LocalTransactionStore.LOCAL_USER_ID,
            type = TxType.INCOME.wireValue,
            amount = 500.0,
            date = "2026-11-28"
        )
        val protectedLocalEntry = HisabTransaction(
            id = "protected_admin_entry",
            userId = LocalTransactionStore.LOCAL_USER_ID,
            type = TxType.EXPENSE.wireValue,
            amount = 200.0,
            date = "2026-11-28"
        )
        val syncedRemote = HisabTransaction(
            id = "synced_1",
            userId = LocalTransactionStore.LOCAL_USER_ID,
            type = TxType.INCOME.wireValue,
            amount = 1000.0,
            date = "2026-11-28"
        )
        val syntheticMirror = HisabTransaction(
            id = "${LocalHisabViewModel.TAKA_JOMA_TX_PREFIX}sub_rejected",
            userId = LocalTransactionStore.LOCAL_USER_ID,
            type = TxType.INCOME.wireValue,
            amount = 300.0,
            date = "2026-11-28"
        )

        val discovered = mutableListOf<String>()
        val merged = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = listOf(syncedRemote),
            local = listOf(localOnly, protectedLocalEntry, syntheticMirror),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = setOf("protected_admin_entry", syntheticMirror.id),
            confirmedServerIds = setOf("synced_1", "protected_admin_entry", syntheticMirror.id),
            isFromCache = false,
            allowRemoteDeleteForId = { it.startsWith(LocalHisabViewModel.TAKA_JOMA_TX_PREFIX) },
            onDiscoveredUnsyncedLocalId = { discovered.add(it) }
        )

        val mergedIds = merged.map { it.id }.toSet()
        assertTrue(mergedIds.contains("synced_1"))
        assertTrue(mergedIds.contains("local_unsynced"))
        assertTrue(mergedIds.contains("protected_admin_entry"))
        assertFalse(mergedIds.contains(syntheticMirror.id))
        assertEquals(listOf("local_unsynced", "protected_admin_entry"), discovered)

        // When snapshot comes from offline cache, even synthetic mirrors shouldn't vanish locally
        val cacheMerged = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = emptyList(),
            local = listOf(protectedLocalEntry),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = emptySet(),
            confirmedServerIds = setOf("protected_admin_entry"),
            isFromCache = true
        )
        assertEquals(listOf("protected_admin_entry"), cacheMerged.map { it.id })
    }

    @Test
    fun memberListEntry_persistsAcrossPrefsResetVaultRecoveryAndCodeValidation() {
        val localStore = LocalTransactionStore(context)
        val memberStore = MemberStore(context)
        val paymentStore = OnlinePaymentStore(context)
        val syncPrefs = CloudSyncPrefsStore(context)

        val vm = LocalHisabViewModel(
            localStore = localStore,
            memberStore = memberStore,
            onlinePaymentStore = paymentStore,
            cloudSyncPrefs = syncPrefs
        )

        var overlongCodeOk = true
        vm.saveMember(
            editingId = null,
            name = "Test Long Code",
            designation = "MPO",
            phone = "01711002233",
            depot = "Rangpur",
            isActive = true,
            code = "C".repeat(55),
            area = "Sadar"
        ) { overlongCodeOk = it }
        assertFalse(overlongCodeOk)
        assertNotNull(vm.controls.value.lastSaveError)
        assertTrue(vm.members.value.isEmpty())

        var createdOk = false
        vm.saveMember(
            editingId = null,
            name = "Rahim Mia",
            designation = "MPO",
            phone = "01711223344",
            depot = "Rangpur",
            isActive = true,
            email = "rahim@example.com",
            address = "Rangpur Sadar",
            joiningDate = "2026-11-28",
            code = "R-201",
            area = "Pirgacha"
        ) { createdOk = it }
        assertTrue(createdOk)
        val created = vm.members.value.single()
        assertEquals("Rahim Mia", created.name)
        assertEquals("R-201", created.code)
        assertEquals("Pirgacha", created.area)

        var updatedOk = false
        vm.saveMember(
            editingId = created.id,
            name = "Rahim Mia Updated",
            designation = "AM",
            phone = "01811223344",
            depot = "Dinajpur",
            isActive = true,
            email = "rahim2@example.com",
            address = "Dinajpur Town",
            joiningDate = "2026-11-28",
            code = "R-202",
            area = "Birampur"
        ) { updatedOk = it }
        assertTrue(updatedOk)

        // Simulate SharedPreferences wipe or stale empty overwrite while DurableLocalVault holds newer revision
        context.getSharedPreferences("hisab_members_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("members_json", "[]")
            .putLong("members_updated_at", 0L)
            .commit()

        val recoveredList = MemberStore(context).loadAll()
        assertEquals(1, recoveredList.size)
        assertEquals("Rahim Mia Updated", recoveredList.single().name)
        assertEquals("R-202", recoveredList.single().code)
        assertEquals("Birampur", recoveredList.single().area)

        // Restart ViewModel and confirm member stays loaded
        val restartedVm = LocalHisabViewModel(
            localStore = LocalTransactionStore(context),
            memberStore = MemberStore(context),
            onlinePaymentStore = OnlinePaymentStore(context),
            cloudSyncPrefs = CloudSyncPrefsStore(context)
        )
        assertEquals(1, restartedVm.members.value.size)
        assertEquals("Rahim Mia Updated", restartedVm.members.value.single().name)
    }

    @Test
    fun staleEmptyPrefsRecoverFromVaultAndAtomicSavesPreserveConcurrentEntries() {
        val localStore = LocalTransactionStore(context)
        val memberStore = MemberStore(context)
        val paymentStore = OnlinePaymentStore(context)
        val takaStore = MemberTakaJomaStore(context)
        val salesStore = MonthlySalesStore(context)
        val syncPrefs = CloudSyncPrefsStore(context)

        val vm = LocalHisabViewModel(
            localStore = localStore,
            memberStore = memberStore,
            onlinePaymentStore = paymentStore,
            takaJomaStore = takaStore,
            monthlySalesStore = salesStore,
            cloudSyncPrefs = syncPrefs
        )

        var txSaved = false
        vm.saveTransaction(
            editingId = null,
            type = TxType.INCOME,
            amount = 2200.0,
            category = "Deposit",
            note = "Initial Entry",
            date = "2026-11-28",
            account = AccountType.CASH
        ) { txSaved = it }
        assertTrue(txSaved)

        var depositSaved = false
        vm.submitMemberTakaJoma(
            submissionId = "sub_vault_rev_1",
            memberId = "m_vault_rev_1",
            name = "Karim",
            code = "K-101",
            depot = "Rangpur",
            bankName = "Cash",
            amount = 1800.0,
            date = "2026-11-28",
            note = "Cash slip",
            photoPath = "",
            slipHash = "hash_vault_rev_1",
            designation = "MPO",
            area = "Sadar"
        ) { depositSaved = it }
        assertTrue(depositSaved)

        var salesSaved = false
        vm.saveMonthlySalesRecord(
            editingId = null,
            yearMonth = "2026-11",
            code = "K-101",
            name = "Karim",
            tpSales = 15000.0,
            tpPlusVat = 17250.0
        ) { salesSaved = it }
        assertTrue(salesSaved)

        // Simulate stale/empty SharedPreferences overwrite with revision=0 while DurableLocalVault has newer revision
        context.getSharedPreferences("hisab_local_transactions_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("transactions_json", "[]")
            .putLong("transactions_updated_at", 0L)
            .commit()
        context.getSharedPreferences("hisab_member_taka_joma_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("submissions_json", "[]")
            .putLong("submissions_updated_at", 0L)
            .commit()
        context.getSharedPreferences("hisab_monthly_sales_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("sales_records_json", "[]")
            .putLong("sales_records_updated_at", 0L)
            .commit()

        assertEquals(2, LocalTransactionStore(context).loadAll().size)
        assertEquals(1, MemberTakaJomaStore(context).loadAll().size)
        assertEquals(1, MonthlySalesStore(context).loadAll().size)

        // Simulate a concurrent background transaction write directly into LocalTransactionStore
        val concurrentTx = HisabTransaction(
            id = "concurrent_synced_tx",
            userId = LocalTransactionStore.LOCAL_USER_ID,
            type = TxType.EXPENSE.wireValue,
            amount = 450.0,
            category = "Transport",
            note = "Concurrent Background Entry",
            date = "2026-11-28",
            account = AccountType.CASH.wireValue,
            createdAt = Timestamp.now(),
            updatedAt = Timestamp.now()
        )
        assertTrue(localStore.updateAtomic { it + concurrentTx }.isSuccess)

        // Saving a new entry via ViewModel must preserve the concurrently written record
        var secondTxSaved = false
        vm.saveTransaction(
            editingId = null,
            type = TxType.INCOME,
            amount = 950.0,
            category = "Deposit",
            note = "Second Entry",
            date = "2026-11-28",
            account = AccountType.BANK
        ) { secondTxSaved = it }
        assertTrue(secondTxSaved)

        val reloadedIds = LocalTransactionStore(context).loadAll().map { it.id }.toSet()
        assertTrue(reloadedIds.contains("concurrent_synced_tx"))
        assertEquals(4, reloadedIds.size)

        // Approval status update via tryUpdateApprovalStatus succeeds & persists
        val rejectRes = takaStore.tryUpdateApprovalStatus(
            submissionId = "sub_vault_rev_1",
            status = com.example.model.TakaJomaStatus.REJECTED,
            reviewedAtMs = 1_760_000_999_000L
        )
        assertTrue(rejectRes.isSuccess)
        assertEquals(
            com.example.model.TakaJomaStatus.REJECTED,
            MemberTakaJomaStore(context).loadAll().single().resolvedStatus
        )

        // Explicit clears stay empty across subsequent SharedPreferences wipes
        takaStore.saveAll(emptyList())
        salesStore.saveAll(emptyList())
        localStore.clearAll()
        context.getSharedPreferences("hisab_local_transactions_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("hisab_member_taka_joma_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("hisab_monthly_sales_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        assertTrue(LocalTransactionStore(context).loadAll().isEmpty())
        assertTrue(MemberTakaJomaStore(context).loadAll().isEmpty())
        assertTrue(MonthlySalesStore(context).loadAll().isEmpty())
    }
}
