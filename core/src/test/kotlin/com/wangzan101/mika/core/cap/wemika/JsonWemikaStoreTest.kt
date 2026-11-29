package com.wangzan101.mika.core.cap.wemika

import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonWemikaStoreTest {
    @Test
    fun stateSurvivesReloadAndMessageIdempotencyIsPreserved() {
        val dir = Files.createTempDirectory("wemika-store").toFile()
        try {
            val file = File(dir, "crm-state.json")
            val first = JsonWemikaStore(file)
            val clock = Instant.parse("2026-11-16T02:00:00Z")
            val contact = WemikaContact(
                personId = WemikaIds.personId("张总"),
                displayName = "张总",
                stage = CrmStage.QUOTED,
                note = "预算评估中",
                createdAt = clock,
                updatedAt = clock,
            )
            first.save(contact)
            val message = IncomingMessage(
                target = "张总",
                conversationId = "wx-1",
                messageId = "m-1",
                text = "请发报价",
                occurredAt = clock,
                source = "test",
                timeMarker = "10:00",
            )
            assertTrue(first.append(message).inserted)
            assertTrue(!first.append(message).inserted)

            val second = JsonWemikaStore(file)
            assertEquals(CrmStage.QUOTED, second.find("张总")?.stage)
            assertEquals("预算评估中", second.find("张总")?.note)
            assertEquals(1, second.list("wx-1").size)
            assertNotNull(file.takeIf(File::isFile))
        } finally {
            dir.deleteRecursively()
        }
    }
}
