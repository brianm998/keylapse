package io.github.brianm998.keylapse.render.proxy

import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyInputProviderTest {
    private val root = Files.createTempDirectory("proxy provider ")
    private val raw = Files.writeString(root.resolve("IMG_1.ARW"), "raw")
    private val store = ProxyStore(root.resolve("proxies"), 10_000_000)
    private val job = FrameJob(raw, 1, emptyMap())
    private var n = 0

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    private fun put(factor: Int) {
        store.put(ProxyKey.of(raw, "19.1", factor), TestMosaic(width = 32, height = 16, digests = false).write(root.resolve("built-${n++}.dng")))
    }

    private fun provider(allowed: (Int) -> Boolean) = ProxyInputProvider(store, "19.1") { _, factor -> allowed(factor) }

    @Test fun `full detail and missing proxies use the original`() {
        put(8)
        assertEquals(PreviewInput.Full, provider { true }.inputFor(job, PreviewDetail.FULL))
        assertEquals(PreviewInput.Full, provider { true }.inputFor(job, PreviewDetail.QUARTER))
    }

    @Test fun `a proxy is used only where the accuracy check allows it`() {
        put(4)
        put(8)
        assertEquals(PreviewInput.Proxy(8), provider { true }.inputFor(job, PreviewDetail.EIGHTH))
        assertEquals(PreviewInput.Full, provider { false }.inputFor(job, PreviewDetail.EIGHTH))
        // The next larger proxy stands in when the smaller one is not allowed; never the other way round.
        assertEquals(PreviewInput.Proxy(4), provider { it == 4 }.inputFor(job, PreviewDetail.EIGHTH))
        assertEquals(PreviewInput.Full, provider { it == 8 }.inputFor(job, PreviewDetail.QUARTER))
    }

    @Test fun `a provider that allows everything gives the 4x proxy for quarter detail, never the 8x one`() {
        put(4)
        put(8)
        assertEquals(PreviewInput.Proxy(4), provider { true }.inputFor(job, PreviewDetail.QUARTER))
    }

    @Test fun `opening holds the file until it is closed`() {
        put(4)
        val p = provider { true }
        assertNull(p.open(job, PreviewInput.Full))
        val source = assertNotNull(p.open(job, PreviewInput.Proxy(4)))
        assertTrue(store.isInUse(ProxyKey.of(raw, "19.1", 4)))
        source.close()
        assertFalse(store.isInUse(ProxyKey.of(raw, "19.1", 4)))
        assertNull(p.open(job, PreviewInput.Proxy(8)))
    }
}
