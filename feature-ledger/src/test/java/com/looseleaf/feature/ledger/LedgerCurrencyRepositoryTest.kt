package com.looseleaf.feature.ledger

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.looseleaf.app.model.CreateTransactionRequest
import com.looseleaf.app.model.Transaction
import com.looseleaf.feature.ledger.data.LedgerDatabase
import com.looseleaf.feature.ledger.data.LedgerRepository
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LedgerCurrencyRepositoryTest {

    private lateinit var db: LedgerDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, LedgerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        LedgerRepository.init(context)
    }

    @After
    fun tearDown() {
        db.close()
        LedgerRepository.clear()
    }

    @Test
    fun `migration 3 to 4 backfills currency columns safely`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbFile = context.getDatabasePath("test_mig_3_4.db")
        dbFile.delete()

        val config = androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbFile.name)
            .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(sqLiteDb: SupportSQLiteDatabase) {
                    sqLiteDb.execSQL(
                        "CREATE TABLE IF NOT EXISTS `cached_transactions` (" +
                            "`local_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `server_id` INTEGER, " +
                            "`amount` INTEGER NOT NULL, `type` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                            "`title` TEXT NOT NULL, `note` TEXT, `payment_method` TEXT, " +
                            "`occurred_at` TEXT NOT NULL, `city_code` TEXT, `wish_id` INTEGER, " +
                            "`footprint_id` INTEGER, `is_installment` INTEGER NOT NULL, " +
                            "`installment_channel_code` TEXT, `installment_total_amount` INTEGER, " +
                            "`installment_months` INTEGER, `installment_monthly_pay` INTEGER, " +
                            "`installment_remain_months` INTEGER, `repayment_day` INTEGER, " +
                            "`source` TEXT, `installment_plan_id` INTEGER, `installment_item_id` INTEGER, " +
                            "`principal_amount` INTEGER NOT NULL, `fee_amount` INTEGER NOT NULL, " +
                            "`sync_status` TEXT NOT NULL, `created_at` TEXT NOT NULL, " +
                            "`updated_at` TEXT, `deleted_at` TEXT)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val v3Db = FrameworkSQLiteOpenHelperFactory().create(config).writableDatabase
        v3Db.execSQL("INSERT INTO cached_transactions (local_id, server_id, amount, type, category, title, occurred_at, is_installment, principal_amount, fee_amount, sync_status, created_at) VALUES (1, 10, 4250, 'expense', '餐饮', '午饭', '2026-11-29T12:00:00+08:00', 0, 0, 0, 'SYNCED', '2026-11-29T12:00:00+08:00')")

        LedgerDatabase.MIGRATION_3_4.migrate(v3Db)

        val c = v3Db.query("SELECT currency, original_amount, exchange_rate FROM cached_transactions WHERE local_id = 1")
        assertEquals(1, c.count)
        c.moveToFirst()
        assertEquals("CNY", c.getString(0))
        assertEquals(4250L, c.getLong(1))
        assertEquals(1.0, c.getDouble(2), 1e-6)
        c.close()

        v3Db.close()
        dbFile.delete()
    }

    @Test
    fun `updateTransactionOptimisticInDb preserves foreign currency when omitted and updates when provided`() = runBlocking {
        val localId = db.transactionDao().insert(
            com.looseleaf.feature.ledger.data.CachedTransactionEntity(
                serverId = 99L,
                amount = 14500L,
                currency = "USD",
                originalAmount = 2000L,
                exchangeRate = 7.25,
                type = "expense",
                category = "订阅",
                title = "Claude",
                occurredAt = "2026-11-29T12:00:00+08:00",
                syncStatus = "SYNCED"
            )
        )

        // 1. 仅改分类（不传 currency/originalAmount/exchangeRate）-> 保留 USD 字段
        val ok1 = LedgerRepository.updateTransactionOptimisticInDb(
            db,
            99L,
            CreateTransactionRequest(
                amount = 14500L,
                type = "expense",
                category = "学习",
                title = "Claude",
                occurredAt = "2026-11-29T12:00:00+08:00"
            )
        )
        assertTrue(ok1)
        val afterQuickEdit = db.transactionDao().getTransactionByLocalId(localId)!!
        assertEquals("USD", afterQuickEdit.currency)
        assertEquals(2000L, afterQuickEdit.originalAmount)
        assertEquals(7.25, afterQuickEdit.exchangeRate, 1e-6)

        // 2. 显式修改币种为 EUR
        val ok2 = LedgerRepository.updateTransactionOptimisticInDb(
            db,
            99L,
            CreateTransactionRequest(
                amount = 15700L,
                currency = "EUR",
                originalAmount = 2000L,
                exchangeRate = 7.85,
                type = "expense",
                category = "学习",
                title = "Claude",
                occurredAt = "2026-11-29T12:00:00+08:00"
            )
        )
        assertTrue(ok2)
        val afterCurrencyEdit = db.transactionDao().getTransactionByLocalId(localId)!!
        assertEquals("EUR", afterCurrencyEdit.currency)
        assertEquals(2000L, afterCurrencyEdit.originalAmount)
        assertEquals(15700L, afterCurrencyEdit.amount)
        assertEquals(7.85, afterCurrencyEdit.exchangeRate, 1e-6)

        // 3. transactionsHaveSameContent 检测币种与原币金额差异
        val baseTx = Transaction(
            id = 99L, amount = 14500L, currency = "USD", originalAmount = 2000L, exchangeRate = 7.25,
            type = "expense", category = "订阅", title = "Claude", occurredAt = "2026-11-29T12:00:00+08:00"
        )
        assertTrue(LedgerRepository.transactionsHaveSameContent(baseTx, baseTx.copy()))
        assertFalse(LedgerRepository.transactionsHaveSameContent(baseTx, baseTx.copy(currency = "EUR")))
        assertFalse(LedgerRepository.transactionsHaveSameContent(baseTx, baseTx.copy(originalAmount = 2100L)))
    }

    @Test
    fun `delete and undo preserves foreign currency fields and delete grace period blocks pull resurrection`() = runBlocking {
        val localId = db.transactionDao().insert(
            com.looseleaf.feature.ledger.data.CachedTransactionEntity(
                serverId = 205L,
                amount = 14500L,
                currency = "USD",
                originalAmount = 2000L,
                exchangeRate = 7.25,
                type = "expense",
                category = "订阅",
                title = "OpenAI API",
                occurredAt = "2026-12-01T15:00:00+08:00",
                syncStatus = "SYNCED"
            )
        )

        val ticket = LedgerRepository.deleteTransaction(205L, db = db)
        assertNotNull(ticket)

        val pendingAfterDelete = db.transactionDao().getTransactionByLocalId(localId)!!
        assertEquals("PENDING_DELETE", pendingAfterDelete.syncStatus)

        // 删除宽限期内的 DELETE 事件不得被 getAllPendingEvents 立即取出，但已在发件箱中待撤销
        assertTrue(db.outboxDao().getAllPendingEvents().isEmpty())
        val storedDelete = db.outboxDao().findEventByTarget(localId, "DELETE")
        assertNotNull(storedDelete)
        assertFalse(storedDelete?.nextRetryAt.isNullOrBlank())

        // 宽限期内拉取到远端旧数据时，不得把 PENDING_DELETE 行复活为 SYNCED
        LedgerRepository.mergeTransactions(
            db,
            listOf(
                Transaction(
                    id = 205L,
                    amount = 14500L,
                    currency = "USD",
                    originalAmount = 2000L,
                    exchangeRate = 7.25,
                    type = "expense",
                    category = "订阅",
                    title = "OpenAI API",
                    occurredAt = "2026-12-01T15:00:00+08:00"
                )
            )
        )
        assertEquals("PENDING_DELETE", db.transactionDao().getTransactionByLocalId(localId)?.syncStatus)

        val restored = LedgerRepository.undoDeleteTransaction(ticket!!, db = db)
        assertTrue(restored)
        assertNull(db.outboxDao().findEventByTarget(localId, "DELETE"))

        val afterUndo = db.transactionDao().getTransactionByLocalId(localId)!!
        assertEquals("SYNCED", afterUndo.syncStatus)
        assertEquals("USD", afterUndo.currency)
        assertEquals(2000L, afterUndo.originalAmount)
        assertEquals(7.25, afterUndo.exchangeRate, 1e-6)
        assertEquals(14500L, afterUndo.amount)
    }
}
