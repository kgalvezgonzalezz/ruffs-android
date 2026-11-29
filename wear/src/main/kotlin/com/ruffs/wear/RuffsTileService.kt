package com.ruffs.wear

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture

/**
 * Tile de RUFFS (desliza desde la esfera): la última respuesta y un botón
 * «Hablar» que abre RUFFS ya escuchando.
 */
class RuffsTileService : TileService() {

    companion object {
        /** Pedir al reloj que vuelva a dibujar el tile (nunca debe cerrar la app). */
        fun refresh(ctx: android.content.Context) {
            runCatching { getUpdater(ctx).requestUpdate(RuffsTileService::class.java) }
        }
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion("1")
            .setFreshnessIntervalMillis(0)
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout()))
            .build()
        return done(tile)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        done(
            ResourceBuilders.Resources.Builder().setVersion("1")
                .addIdToImageMapping(
                    "logo",
                    ResourceBuilders.ImageResource.Builder()
                        .setAndroidResourceByResId(
                            ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(R.drawable.ruffs_logo).build(),
                        ).build(),
                ).build(),
        )

    private fun layout(): LayoutElementBuilders.LayoutElement {
        val last = WatchLink.history(this).firstOrNull()
        val lastText = when {
            last == null -> getString(R.string.tile_empty)
            last.answer == null && last.id == WatchLink.pendingId(this) -> getString(R.string.thinking)
            last.answer == null -> getString(R.string.lost_short)
            else -> last.answer
        }
        val open = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .addKeyToExtraMapping(MainActivity.EXTRA_LISTEN, ActionBuilders.AndroidBooleanExtra.Builder().setValue(true).build())
                    .build(),
            ).build()
        val openOnly = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder().setPackageName(packageName).setClassName(MainActivity::class.java.name).build(),
            ).build()

        // Diseño Prisma (tema predeterminado de RUFFS): logo, nombre en cian, botón violeta
        val logo = LayoutElementBuilders.Image.Builder().setResourceId("logo").setWidth(dp(34f)).setHeight(dp(36f)).build()
        val title = text(getString(R.string.app_name), 12f, 0xFF19E6FF.toInt(), bold = true, maxLines = 1)
        val body = LayoutElementBuilders.Box.Builder()
            .setWidth(expand()).setHeight(wrap())
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setClickable(ModifiersBuilders.Clickable.Builder().setId("open").setOnClick(openOnly).build())
                    .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(6f)).setEnd(dp(6f)).build())
                    .build(),
            )
            .addContent(text(lastText, 13f, 0xFFE9EBFF.toInt(), maxLines = 3))
            .build()
        val button = LayoutElementBuilders.Box.Builder()
            .setWidth(dp(110f)).setHeight(dp(44f))
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setBackground(
                        ModifiersBuilders.Background.Builder()
                            .setColor(argb(0xFF8B5CFF.toInt()))
                            .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(22f)).build())
                            .build(),
                    )
                    .setClickable(ModifiersBuilders.Clickable.Builder().setId("talk").setOnClick(open).build())
                    .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(getString(R.string.talk)).build())
                    .build(),
            )
            .addContent(text(getString(R.string.talk), 15f, 0xFFFFFFFF.toInt(), bold = true, maxLines = 1))
            .build()

        return LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setModifiers(
                ModifiersBuilders.Modifiers.Builder()
                    .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(22f)).setEnd(dp(22f)).build())
                    .build(),
            )
            .addContent(logo)
            .addContent(title)
            .addContent(spacer(4f))
            .addContent(body)
            .addContent(spacer(10f))
            .addContent(button)
            .build()
    }

    private fun spacer(h: Float) = LayoutElementBuilders.Spacer.Builder().setHeight(dp(h)).build()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, maxLines: Int = 2) =
        LayoutElementBuilders.Text.Builder()
            .setText(s)
            .setMaxLines(maxLines)
            .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
            .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
            .setFontStyle(
                LayoutElementBuilders.FontStyle.Builder()
                    .setSize(sp(size))
                    .setColor(argb(color))
                    .setWeight(if (bold) LayoutElementBuilders.FONT_WEIGHT_BOLD else LayoutElementBuilders.FONT_WEIGHT_NORMAL)
                    .build(),
            )
            .build()

    private fun <T> done(value: T): ListenableFuture<T> = CallbackToFutureAdapter.getFuture { it.set(value); "ruffs-tile" }
}
