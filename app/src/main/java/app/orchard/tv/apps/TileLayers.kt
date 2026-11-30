package app.orchard.tv.apps

/**
 * The meta-data an app puts in its `<application>` to give Aerial a two-layer tile
 * (AppCatalog.layered, TileArtFactory.fromLayers): each names a 16:9 drawable resource of the
 * same size, the background covering the tile and the foreground its mark, transparent around it.
 */
object TileLayers {
    const val BACKGROUND = "app.orchard.tv.tile.background"
    const val FOREGROUND = "app.orchard.tv.tile.foreground"
}
