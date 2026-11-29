package com.example

import com.example.data.BackupExporter
import com.example.data.CloudAutoSyncRepository
import com.example.model.AccountType
import com.example.model.HisabTransaction
import com.example.model.Member
import com.example.model.MemberTakaJoma
import com.example.model.MonthlySalesRecord
import com.example.model.OnlinePaymentConfig
import com.example.model.TakaJomaStatus
import com.example.model.TxType
import com.example.ui.LocalHisabViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermanentDataPreservationUnitTest {

    @Test
    fun mergeRemoteAndLocal_preservesAllAdminAndMemberSubmittedRecords() {
        val adminTx = HisabTransaction(
            id = "admin_tx_1",
            userId = "local_user",
            type = TxType.INCOME.wireValue,
            amount = 5000.0,
            date = "2026-11-28",
            account = AccountType.CASH.wireValue
        )
        val memberTx = HisabTransaction(
            id = "member_tx_1",
            userId = "member:m_1",
            type = TxType.EXPENSE.wireValue,
            amount = 350.0,
            date = "2026-11-28",
            account = AccountType.CASH.wireValue
        )
        val rejectedMirrorTx = HisabTransaction(
            id = "${LocalHisabViewModel.TAKA_JOMA_TX_PREFIX}sub_rejected",
            userId = "local_user",
            type = TxType.INCOME.wireValue,
            amount = 1200.0,
            date = "2026-11-28",
            account = AccountType.BANK.wireValue
        )
        val remoteTx = HisabTransaction(
            id = "remote_tx_1",
            userId = "local_user",
            type = TxType.INCOME.wireValue,
            amount = 2000.0,
            date = "2026-11-28",
            account = AccountType.BANK.wireValue
        )

        val discoveredTxIds = mutableListOf<String>()
        val mergedTx = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = listOf(remoteTx),
            local = listOf(adminTx, memberTx, rejectedMirrorTx),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = setOf(adminTx.id, memberTx.id, rejectedMirrorTx.id),
            confirmedServerIds = setOf(adminTx.id, memberTx.id, rejectedMirrorTx.id, remoteTx.id),
            isFromCache = false,
            allowRemoteDeleteForId = { it.startsWith(LocalHisabViewModel.TAKA_JOMA_TX_PREFIX) },
            onDiscoveredUnsyncedLocalId = { discoveredTxIds.add(it) }
        )
        val mergedTxIds = mergedTx.map { it.id }.toSet()
        assertTrue(mergedTxIds.contains(adminTx.id))
        assertTrue(mergedTxIds.contains(memberTx.id))
        assertTrue(mergedTxIds.contains(remoteTx.id))
        assertFalse(mergedTxIds.contains(rejectedMirrorTx.id))
        assertEquals(listOf(adminTx.id, memberTx.id), discoveredTxIds)

        // MemberTakaJoma submissions (member + admin) never vanish on merge
        val memberSubmit = MemberTakaJoma(
            id = "sub_member_1",
            memberId = "m_1",
            name = "Karim",
            code = "M-101",
            depot = "Rangpur",
            bankName = "bKash",
            amount = 3500.0,
            date = "2026-11-28",
            submittedByRole = "MEMBER",
            approvalStatus = TakaJomaStatus.PENDING.wireValue
        )
        val mergedDeposits = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = emptyList(),
            local = listOf(memberSubmit),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = setOf(memberSubmit.id),
            confirmedServerIds = setOf(memberSubmit.id),
            isFromCache = false
        )
        assertEquals(listOf(memberSubmit.id), mergedDeposits.map { it.id })

        // Members and MonthlySalesRecords never vanish on merge
        val member = Member(
            id = "m_1",
            name = "Karim",
            designation = "MPO",
            phone = "01700000000",
            depot = "Rangpur",
            code = "M-101"
        )
        val mergedMembers = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = emptyList(),
            local = listOf(member),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = setOf(member.id),
            confirmedServerIds = setOf(member.id),
            isFromCache = false
        )
        assertEquals(listOf(member.id), mergedMembers.map { it.id })

        val sales = MonthlySalesRecord(
            id = "sales_1",
            yearMonth = "2026-11",
            code = "M-101",
            name = "Karim",
            tpSales = 10000.0,
            tpPlusVat = 11500.0
        )
        val mergedSales = CloudAutoSyncRepository.mergeRemoteAndLocal(
            remote = emptyList(),
            local = listOf(sales),
            idSelector = { CloudAutoSyncRepository.sanitizeId(it.id) },
            pendingUpserts = emptySet(),
            pendingDeletes = setOf(sales.id),
            confirmedServerIds = setOf(sales.id),
            isFromCache = false
        )
        assertEquals(listOf(sales.id), mergedSales.map { it.id })
    }

    @Test
    fun backupRoundTrip_preservesBothAdminEntriesAndMemberSubmitData() {
        val adminTx = HisabTransaction(
            id = "tx_admin_keep",
            userId = "local_user",
            type = TxType.INCOME.wireValue,
            amount = 4200.0,
            category = "Sales",
            note = "Admin Entry",
            date = "2026-11-28",
            account = AccountType.CASH.wireValue
        )
        val memberSubmission = MemberTakaJoma(
            id = "sub_member_keep",
            memberId = "m_1",
            name = "Rahim",
            code = "R-10",
            depot = "Dhaka",
            bankName = "Nagad",
            amount = 1800.0,
            date = "2026-11-28",
            submittedByRole = "MEMBER"
        )
        val json = BackupExporter.buildFullAppBackupJson(
            transactions = listOf(adminTx),
            members = emptyList(),
            memberTakaJoma = listOf(memberSubmission),
            monthlySales = emptyList(),
            onlinePaymentConfig = OnlinePaymentConfig(),
            memberAppDownloadUrl = ""
        )
        val parsed = BackupExporter.parseFullAppBackupJson(json).getOrThrow()
        assertEquals(1, parsed.transactions.size)
        assertEquals("tx_admin_keep", parsed.transactions.single().id)
        assertEquals(1, parsed.memberTakaJoma.size)
        assertEquals("sub_member_keep", parsed.memberTakaJoma.single().id)
    }
}
