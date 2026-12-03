package com.looseleaf.feature.ledger

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.looseleaf.feature.ledger.data.LedgerDatabase
import com.looseleaf.feature.ledger.data.LedgerOutboxEventEntity
import com.looseleaf.feature.ledger.data.LedgerRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LedgerDelayedRetryTest {

    private lateinit var db: LedgerDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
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
    fun `getEarliestFuturePendingRetryAt ignores failed and past events and picks nearest future retry`() = runBlocking {
        val now = "2026-12-03T10:00:00Z"
        val dao = db.outboxDao()

        dao.insert(
            LedgerOutboxEventEntity(
                eventId = UUID.randomUUID().toString(),
                action = "DELETE",
                payload = "{}",
                localTargetId = 1L,
                serverTargetId = 10L,
                clientRequestId = "crid-past",
                sequence = 1L,
                enqueuedAt = "2026-12-03T09:59:00Z",
                nextRetryAt = "2026-12-03T09:59:30Z"
            )
        )
        dao.insert(
            LedgerOutboxEventEntity(
                eventId = UUID.randomUUID().toString(),
                action = "CREATE",
                payload = "{}",
                localTargetId = 2L,
                serverTargetId = null,
                clientRequestId = "crid-failed",
                sequence = 2L,
                enqueuedAt = "2026-12-03T09:59:00Z",
                nextRetryAt = "2026-12-03T10:00:02Z",
                failedAt = "2026-12-03T09:59:50Z"
            )
        )
        assertNull(dao.getEarliestFuturePendingRetryAt(now))

        dao.insert(
            LedgerOutboxEventEntity(
                eventId = UUID.randomUUID().toString(),
                action = "DELETE",
                payload = "{}",
                localTargetId = 3L,
                serverTargetId = 30L,
                clientRequestId = "crid-later",
                sequence = 3L,
                enqueuedAt = now,
                nextRetryAt = "2026-12-03T10:01:00Z"
            )
        )
        dao.insert(
            LedgerOutboxEventEntity(
                eventId = UUID.randomUUID().toString(),
                action = "DELETE",
                payload = "{}",
                localTargetId = 4L,
                serverTargetId = 40L,
                clientRequestId = "crid-sooner",
                sequence = 4L,
                enqueuedAt = now,
                nextRetryAt = "2026-12-03T10:00:08Z"
            )
        )

        assertEquals("2026-12-03T10:00:08Z", dao.getEarliestFuturePendingRetryAt(now))
    }
}
