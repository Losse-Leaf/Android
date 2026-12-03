package com.looseleaf.app

import com.looseleaf.app.darkroom.SignedMediaUrlKeyer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedMediaUrlKeyerTest {

    @Test
    fun `isTransientAuthParam matches transient signature params case-insensitively`() {
        assertTrue(SignedMediaUrlKeyer.isTransientAuthParam("sig"))
        assertTrue(SignedMediaUrlKeyer.isTransientAuthParam("EXP"))
        assertTrue(SignedMediaUrlKeyer.isTransientAuthParam("Token"))
        assertTrue(SignedMediaUrlKeyer.isTransientAuthParam("X-Amz-Signature"))
        assertTrue(SignedMediaUrlKeyer.isTransientAuthParam("x-amz-credential"))
        assertFalse(SignedMediaUrlKeyer.isTransientAuthParam("key"))
        assertFalse(SignedMediaUrlKeyer.isTransientAuthParam("w"))
    }

    @Test
    fun `normalizeMediaCacheKey strips expiring signature params and stabilizes cache key across resigns`() {
        val u1 = "https://hub.example/api/v1/media/thumb?key=photos/1.jpg&w=800&sig=aaa&exp=1700000100"
        val u2 = "https://hub.example/api/v1/media/thumb?w=800&key=photos/1.jpg&sig=bbb&exp=1700003700"
        assertEquals(
            "https://hub.example/api/v1/media/thumb?key=photos%2F1.jpg&w=800",
            SignedMediaUrlKeyer.normalizeMediaCacheKey(u1)
        )
        assertEquals(
            SignedMediaUrlKeyer.normalizeMediaCacheKey(u1),
            SignedMediaUrlKeyer.normalizeMediaCacheKey(u2)
        )

        val r2 = "https://bucket.r2.cloudflarestorage.com/p/1.jpg?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=1234"
        assertEquals(
            "https://bucket.r2.cloudflarestorage.com/p/1.jpg",
            SignedMediaUrlKeyer.normalizeMediaCacheKey(r2)
        )
        assertNull(SignedMediaUrlKeyer.normalizeMediaCacheKey("content://media/external/images/1"))
    }
}
