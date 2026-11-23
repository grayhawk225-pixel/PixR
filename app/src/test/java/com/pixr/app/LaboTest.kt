package com.pixr.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LaboTest {
    private val item = LaboItem(
        id = "p1700000000000", createdAt = 1700000000000L, status = LaboStatus.DONE, frames = 9,
        message = "Enregistrée = OK\nsur deux lignes", finalUri = "content://media/external/images/media/42",
        width = 4096, height = 3072, attempts = 2
    )

    @Test
    fun metaRoundTrip() {
        val back = LaboMeta.decode(LaboMeta.encode(item))!!
        assertEquals(item.copy(message = "Enregistrée = OK sur deux lignes"), back)
    }

    @Test
    fun metaToleratesMissingOrBadFields() {
        assertNull(LaboMeta.decode("status=DONE\n"))
        val d = LaboMeta.decode("id=p1\nstatus=INCONNU\nframes=abc\n")!!
        assertEquals(LaboStatus.PENDING, d.status)
        assertEquals(0, d.frames)
        assertNull(d.finalUri)
    }

    @Test
    fun interruptedProcessingGoesBackToQueue() {
        val r = LaboMeta.recover(item.copy(status = LaboStatus.RUNNING))
        assertEquals(LaboStatus.PENDING, r.status)
        assertEquals(item, LaboMeta.recover(item))
        val failed = item.copy(status = LaboStatus.FAILED)
        assertEquals(failed, LaboMeta.recover(failed))
    }

    @Test
    fun oldestPendingIsProcessedFirst() {
        val a = item.copy(id = "a", createdAt = 30, status = LaboStatus.PENDING)
        val b = item.copy(id = "b", createdAt = 10, status = LaboStatus.PENDING)
        val c = item.copy(id = "c", createdAt = 5, status = LaboStatus.DONE)
        val d = item.copy(id = "d", createdAt = 1, status = LaboStatus.FAILED)
        assertEquals("b", LaboMeta.nextToProcess(listOf(a, b, c, d))!!.id)
        assertNull(LaboMeta.nextToProcess(listOf(c, d)))
    }
}
