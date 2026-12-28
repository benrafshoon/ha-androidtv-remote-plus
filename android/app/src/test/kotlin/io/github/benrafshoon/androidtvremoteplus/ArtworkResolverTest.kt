package io.github.benrafshoon.androidtvremoteplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkResolverTest {
    @Test
    fun hasDescriptiveMetadataRequiresNonBlankTextField() {
        assertFalse(ArtworkResolver.hasDescriptiveMetadata { null })
        assertFalse(ArtworkResolver.hasDescriptiveMetadata { "" })
        assertFalse(ArtworkResolver.hasDescriptiveMetadata { "   " })

        for (key in ArtworkResolver.DESCRIPTIVE_TEXT_KEYS) {
            assertTrue(
                "Expected $key to count as descriptive metadata",
                ArtworkResolver.hasDescriptiveMetadata { if (it == key) "Value" else "" }
            )
        }
    }

    @Test
    fun fitWithinMaxSizePreservesNativeSizeUpToLimit() {
        assertEquals(192 to 192, ArtworkResolver.fitWithinMaxSize(192, 192))
        assertEquals(512 to 512, ArtworkResolver.fitWithinMaxSize(512, 512))
    }

    @Test
    fun fitWithinMaxSizeDownscalesPreservingAspectRatio() {
        assertEquals(512 to 512, ArtworkResolver.fitWithinMaxSize(1024, 1024))
        assertEquals(512 to 256, ArtworkResolver.fitWithinMaxSize(1024, 512))
        assertEquals(256 to 512, ArtworkResolver.fitWithinMaxSize(512, 1024))
    }

    @Test
    fun extractPlayStoreIconUrlRewritesSizeSuffixInEitherAttributeOrder() {
        val htmlPropertyFirst = """
            <meta property="og:image" content="https://play-lh.googleusercontent.com/abc123=s0-br30">
        """.trimIndent()
        assertEquals(
            "https://play-lh.googleusercontent.com/abc123=s512",
            ArtworkResolver.extractPlayStoreIconUrl(htmlPropertyFirst)
        )

        val htmlContentFirst = """
            <meta content='https://lh3.googleusercontent.com/xyz789' property='og:image' />
        """.trimIndent()
        assertEquals(
            "https://lh3.googleusercontent.com/xyz789=s512",
            ArtworkResolver.extractPlayStoreIconUrl(htmlContentFirst)
        )
    }

    @Test
    fun extractPlayStoreIconUrlRejectsNonPlayIconHostsAndMissingTags() {
        val wrongHost = """
            <meta property="og:image" content="https://play.google.com/images/default.png">
        """.trimIndent()
        assertNull(ArtworkResolver.extractPlayStoreIconUrl(wrongHost))
        assertNull(ArtworkResolver.extractPlayStoreIconUrl("<html><head></head></html>"))
    }
}
