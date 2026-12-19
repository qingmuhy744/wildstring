package com.wildstring.app

import com.wildstring.app.ui.catalogGapArtist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CatalogGapTest {
    @Test fun onlyExplicitSingleArtistTriggersReferenceLookup() {
        assertNull(catalogGapArtist("帮我看看万能青年旅店的代表作缺了哪些"))
        assertNull(catalogGapArtist("许嵩和王菲的代表作"))
        assertNull(catalogGapArtist("播放许嵩的歌"))
        assertEquals("许嵩", catalogGapArtist("许嵩的代表作"))
    }
}
