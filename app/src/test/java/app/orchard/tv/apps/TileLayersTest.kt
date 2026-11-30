package app.orchard.tv.apps

import org.junit.Assert.assertEquals
import org.junit.Test

class TileLayersTest {
    /** The names apps put in their manifests: changing them breaks every app that declares them. */
    @Test
    fun theMetaDataNamesAreTheDocumentedOnes() {
        assertEquals("app.orchard.tv.tile.background", TileLayers.BACKGROUND)
        assertEquals("app.orchard.tv.tile.foreground", TileLayers.FOREGROUND)
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class TileFromLayersTest {
    @Test
    fun theForegroundIsKeptApartAsTheLogoLayerWhereItDraws() {
        val w = TileArtFactory.W
        val h = TileArtFactory.H
        val back = android.graphics.drawable.ColorDrawable(0xFF202020.toInt()).apply { setBounds(0, 0, w, h) }
        // A mark in the middle third of a same-sized transparent layer.
        val fore = object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                canvas.drawRect(
                    (b.left + b.width() / 3).toFloat(), (b.top + b.height() / 3).toFloat(),
                    (b.left + b.width() * 2 / 3).toFloat(), (b.top + b.height() * 2 / 3).toFloat(),
                    android.graphics.Paint().apply { color = android.graphics.Color.WHITE },
                )
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit
            @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        }
        val art = TileArtFactory.fromLayers(back, fore)
        org.junit.Assert.assertNotNull(art.fore)
        assertEquals(w, art.back.width)
        assertEquals(1f / 3f, art.foreAt.left, 0.02f)
        assertEquals(2f / 3f, art.foreAt.right, 0.02f)
        assertEquals(1f / 3f, art.foreAt.top, 0.02f)
    }
}
