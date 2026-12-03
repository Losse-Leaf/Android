package com.looseleaf.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.looseleaf.app.data.api.APIClient
import com.looseleaf.app.data.local.AppDatabase
import com.looseleaf.app.data.local.OutboxEventEntity
import com.looseleaf.app.data.sync.MediaOutboxCoordinator
import com.looseleaf.app.data.sync.OfflineMediaEntryPayload
import com.looseleaf.app.data.sync.OfflineMediaFileItem
import com.looseleaf.app.data.sync.SyncManager
import com.looseleaf.app.model.Attachment
import com.looseleaf.app.model.CreateEntryRequest
import com.looseleaf.app.model.LifeEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaOutboxCoordinatorTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `多图上传部分失败后重试不得重复上传已成功图片`() = runBlocking {
        val uploadCalls = ConcurrentHashMap<String, Int>()
        var failSecondOnce = true

        val outboxDir = File(context.filesDir, "outbox_media").apply { mkdirs() }
        val file1 = File(outboxDir, "test_photo_1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val file2 = File(outboxDir, "test_photo_2.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        var capturedCreateReq: CreateEntryRequest? = null
        val coordinator = MediaOutboxCoordinator(
            context = context,
            database = db,
            apiClient = APIClient.getInstance(context),
            json = json,
            notifyLocalWrite = {},
            scheduleSync = {},
            itemUploader = { _, file ->
                val count = uploadCalls.merge(file.name, 1, Int::plus) ?: 1
                if (file.name == "test_photo_2.jpg" && failSecondOnce) {
                    failSecondOnce = false
                    throw IOException("simulated transient error on photo 2 (attempt $count)")
                }
                val id = if (file.name == "test_photo_1.jpg") 101L else 102L
                Attachment(
                    id = id,
                    objectKey = "entries/${file.name}",
                    originalFilename = file.name,
                    mimeType = "image/jpeg",
                    size = file.length(),
                    url = "https://example.com/${file.name}"
                )
            },
            entryCreator = { req ->
                capturedCreateReq = req
                LifeEntry(
                    id = 888L,
                    type = req.type,
                    title = req.title,
                    content = req.content,
                    occurredAt = req.occurredAt,
                    location = req.location,
                    attachments = (req.attachmentIds ?: emptyList()).map { id ->
                        Attachment(
                            id = id,
                            objectKey = "entries/$id.jpg",
                            originalFilename = "$id.jpg",
                            mimeType = "image/jpeg",
                            url = "https://example.com/$id.jpg"
                        )
                    }
                )
            }
        )

        val localId = coordinator.createMediaEntryOffline(
            localImageFilePath = file1.absolutePath,
            mimeType = "image/jpeg",
            width = 1000,
            height = 800,
            req = CreateEntryRequest(
                type = "life",
                title = "",
                content = "",
                occurredAt = "2026-11-26T12:00:00+08:00",
                location = "上海市 · 延安东路"
            ),
            additionalMediaFiles = listOf(
                OfflineMediaFileItem(
                    filePath = file2.absolutePath,
                    mimeType = "image/jpeg",
                    width = 1200,
                    height = 900
                )
            )
        )

        val firstEvent = db.outboxDao().findEventByTarget("media_entry", localId, "CREATE")!!

        // 第 1 次尝试：第 1 张上传成功，第 2 张失败抛错
        val firstFailed = runCatching { coordinator.replayOutboxEvent(firstEvent) }.isFailure
        assertTrue("第 1 次应因第 2 张失败而抛出异常", firstFailed)
        assertEquals(1, uploadCalls["test_photo_1.jpg"])
        assertEquals(1, uploadCalls["test_photo_2.jpg"])

        // 验证第 1 张上传结果已回写到 Outbox 载荷断点中
        val checkpointedEvent = db.outboxDao().findEventById(firstEvent.eventId)!!
        val checkpointedPayload = json.decodeFromString<OfflineMediaEntryPayload>(checkpointedEvent.payload)
        assertEquals(101L, checkpointedPayload.files[0].uploadedAttachment?.id)
        assertNull(checkpointedPayload.files[1].uploadedAttachment)

        // 第 2 次重试：第 1 张必须直接复用断点，只上传第 2 张
        coordinator.replayOutboxEvent(checkpointedEvent)

        assertEquals("第 1 张不得被重复上传", 1, uploadCalls["test_photo_1.jpg"])
        assertEquals("第 2 张在重试时只补充上传 1 次", 2, uploadCalls["test_photo_2.jpg"])
        assertEquals(listOf(101L, 102L), capturedCreateReq?.attachmentIds)
        assertEquals("", capturedCreateReq?.content)
        assertNull(db.outboxDao().findEventById(firstEvent.eventId))
    }

    @Test
    fun `media CREATE 回放完成后必须将飞行期间排队的 UPDATE 绑定到真实 serverId`() = runBlocking {
        val outboxDir = File(context.filesDir, "outbox_media").apply { mkdirs() }
        val file1 = File(outboxDir, "test_bind_photo.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        val coordinator = MediaOutboxCoordinator(
            context = context,
            database = db,
            apiClient = APIClient.getInstance(context),
            json = json,
            notifyLocalWrite = {},
            scheduleSync = {},
            itemUploader = { _, file ->
                Attachment(
                    id = 301L,
                    objectKey = "entries/${file.name}",
                    originalFilename = file.name,
                    mimeType = "image/jpeg",
                    size = file.length(),
                    url = "https://example.com/${file.name}"
                )
            },
            entryCreator = { req ->
                LifeEntry(
                    id = 9527L,
                    type = req.type,
                    title = req.title,
                    content = req.content,
                    occurredAt = req.occurredAt,
                    location = req.location,
                    attachments = emptyList()
                )
            }
        )

        val localId = coordinator.createMediaEntryOffline(
            localImageFilePath = file1.absolutePath,
            mimeType = "image/jpeg",
            width = 1000,
            height = 800,
            req = CreateEntryRequest(
                type = "life",
                title = "初稿",
                content = "待编辑正文",
                occurredAt = "2026-11-26T12:00:00+08:00"
            )
        )

        val pendingUpdate = OutboxEventEntity(
            eventId = "ev-pending-update-1",
            entityType = "entry",
            action = "UPDATE",
            payload = json.encodeToString(
                CreateEntryRequest(
                    type = "life",
                    title = "离线改稿",
                    content = "更新后正文",
                    occurredAt = "2026-11-26T12:00:00+08:00"
                )
            ),
            localTargetId = localId,
            serverTargetId = null,
            createdAt = "2026-11-26T12:01:00+08:00"
        )
        db.outboxDao().insert(pendingUpdate)

        val mediaEvent = db.outboxDao().findEventByTarget("media_entry", localId, "CREATE")!!
        coordinator.replayOutboxEvent(mediaEvent)

        val rebound = db.outboxDao().findEventById(pendingUpdate.eventId)
        assertNotNull(rebound)
        assertEquals(9527L, rebound?.serverTargetId)
        assertNull(rebound?.failedAt)

        val updatedEntry = db.entryDao().getEntryByLocalId(localId)!!
        assertEquals(9527L, updatedEntry.serverId)
        assertEquals(SyncManager.STATUS_PENDING_UPDATE, updatedEntry.syncStatus)
    }

    @Test
    fun `media outbox 回放遭遇 CancellationException 时向上传播且不标失败`() = runBlocking {
        val outboxDir = File(context.filesDir, "outbox_media").apply { mkdirs() }
        val file1 = File(outboxDir, "test_cancel_1.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        val file2 = File(outboxDir, "test_cancel_2.jpg").apply { writeBytes(byteArrayOf(3, 4)) }

        val coordinator = MediaOutboxCoordinator(
            context = context,
            database = db,
            apiClient = APIClient.getInstance(context),
            json = json,
            notifyLocalWrite = {},
            scheduleSync = {},
            itemUploader = { _, file ->
                if (file.name == "test_cancel_2.jpg") {
                    throw CancellationException("worker cancelled")
                }
                Attachment(
                    id = 401L,
                    objectKey = "entries/${file.name}",
                    originalFilename = file.name,
                    mimeType = "image/jpeg",
                    size = file.length(),
                    url = "https://example.com/${file.name}"
                )
            },
            entryCreator = {
                error("should not create entry after cancellation")
            }
        )

        val localId = coordinator.createMediaEntryOffline(
            localImageFilePath = file1.absolutePath,
            mimeType = "image/jpeg",
            width = 800,
            height = 600,
            req = CreateEntryRequest(
                type = "life",
                title = "",
                content = "cancel test",
                occurredAt = "2026-11-26T12:00:00+08:00"
            ),
            additionalMediaFiles = listOf(
                OfflineMediaFileItem(
                    filePath = file2.absolutePath,
                    mimeType = "image/jpeg",
                    width = 800,
                    height = 600
                )
            )
        )

        val mediaEvent = db.outboxDao().findEventByTarget("media_entry", localId, "CREATE")!!
        val thrown = runCatching { coordinator.replayOutboxEvent(mediaEvent) }.exceptionOrNull()
        assertTrue("CancellationException 必须继续向上传播", thrown is CancellationException)

        val survivingEvent = db.outboxDao().findEventById(mediaEvent.eventId)
        assertNotNull("取消不能丢弃发件箱事件", survivingEvent)
        assertNull("取消不能把事件标为 FAILED", survivingEvent?.failedAt)
        assertEquals("取消不能计入重试失败次数", 0, survivingEvent?.retryCount)
        val payloadAfterCancel = json.decodeFromString<OfflineMediaEntryPayload>(survivingEvent!!.payload)
        assertEquals(401L, payloadAfterCancel.files[0].uploadedAttachment?.id)
        assertNull(payloadAfterCancel.files[1].uploadedAttachment)
    }
}
