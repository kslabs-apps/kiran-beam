package com.ks.beam.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Clean-room vector icons on a 24x24 grid (1.75dp rounded stroke, matching JaiIcons/ZipIcons). */
object BeamIcons {
    private fun icon(name: String, filled: PathBuilder.() -> Unit = {}, stroked: PathBuilder.() -> Unit = {}) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(fill = SolidColor(Color.White), pathBuilder = filled)
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = stroked,
            )
        }.build()

    val Cast = icon("cast", stroked = {
        moveTo(3f, 8f); lineTo(3f, 6f); quadTo(3f, 4f, 5f, 4f)
        lineTo(19f, 4f); quadTo(21f, 4f, 21f, 6f)
        lineTo(21f, 18f); quadTo(21f, 20f, 19f, 20f); lineTo(14f, 20f)
        moveTo(3f, 12f); quadTo(11f, 12f, 11f, 20f)
        moveTo(3f, 16f); quadTo(7f, 16f, 7f, 20f)
    }, filled = {
        addCircle(3.6f, 19.4f, 1.3f)
    })

    val CastConnected = icon("castconnected", stroked = {
        moveTo(3f, 8f); lineTo(3f, 6f); quadTo(3f, 4f, 5f, 4f)
        lineTo(19f, 4f); quadTo(21f, 4f, 21f, 6f)
        lineTo(21f, 18f); quadTo(21f, 20f, 19f, 20f); lineTo(14f, 20f)
        moveTo(3f, 12f); quadTo(11f, 12f, 11f, 20f)
        moveTo(3f, 16f); quadTo(7f, 16f, 7f, 20f)
        moveTo(9f, 10f); lineTo(12f, 13f); lineTo(17f, 8f)
    }, filled = {
        addCircle(3.6f, 19.4f, 1.3f)
    })

    val ScreenShare = icon("screenshare", stroked = {
        moveTo(4f, 5f); lineTo(20f, 5f); quadTo(21.5f, 5f, 21.5f, 6.5f)
        lineTo(21.5f, 15.5f); quadTo(21.5f, 17f, 20f, 17f)
        lineTo(4f, 17f); quadTo(2.5f, 17f, 2.5f, 15.5f)
        lineTo(2.5f, 6.5f); quadTo(2.5f, 5f, 4f, 5f); close()
        moveTo(8f, 20f); lineTo(16f, 20f)
        moveTo(12f, 17f); lineTo(12f, 20f)
        moveTo(12f, 14f); lineTo(12f, 8.5f)
        moveTo(9.2f, 11.2f); lineTo(12f, 8.5f); lineTo(14.8f, 11.2f)
    })

    val Tv = icon("tv", stroked = {
        moveTo(4f, 5f); lineTo(20f, 5f); quadTo(21.5f, 5f, 21.5f, 6.5f)
        lineTo(21.5f, 15.5f); quadTo(21.5f, 17f, 20f, 17f)
        lineTo(4f, 17f); quadTo(2.5f, 17f, 2.5f, 15.5f)
        lineTo(2.5f, 6.5f); quadTo(2.5f, 5f, 4f, 5f); close()
        moveTo(8.5f, 20f); lineTo(15.5f, 20f)
        moveTo(12f, 17f); lineTo(12f, 20f)
    })

    val Speaker = icon("speaker", stroked = {
        moveTo(7f, 3.5f); lineTo(17f, 3.5f); quadTo(18.5f, 3.5f, 18.5f, 5f)
        lineTo(18.5f, 19f); quadTo(18.5f, 20.5f, 17f, 20.5f)
        lineTo(7f, 20.5f); quadTo(5.5f, 20.5f, 5.5f, 19f)
        lineTo(5.5f, 5f); quadTo(5.5f, 3.5f, 7f, 3.5f); close()
        addCircle(12f, 14f, 3.2f)
    }, filled = {
        addCircle(12f, 7.5f, 1.3f)
    })

    val Play = icon("play", filled = {
        moveTo(7f, 5.2f); lineTo(19f, 12f); lineTo(7f, 18.8f); close()
    })

    val Pause = icon("pause", filled = {
        moveTo(6.5f, 5f); lineTo(10.5f, 5f); lineTo(10.5f, 19f); lineTo(6.5f, 19f); close()
        moveTo(13.5f, 5f); lineTo(17.5f, 5f); lineTo(17.5f, 19f); lineTo(13.5f, 19f); close()
    })

    val Stop = icon("stop", filled = {
        moveTo(6f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(6f, 18f); close()
    })

    val Replay10 = icon("replay10", stroked = {
        moveTo(12f, 5f); arcTo(7f, 7f, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = 5.3f, y1 = 14.2f)
        moveTo(12f, 5f); lineTo(9f, 2.5f)
        moveTo(12f, 5f); lineTo(9f, 7.8f)
        moveTo(10.2f, 11.2f); lineTo(11.3f, 10.2f); lineTo(11.3f, 15.2f)
        addCircle(14.5f, 12.7f, 2.1f)
    })

    val Forward10 = icon("forward10", stroked = {
        moveTo(12f, 5f); arcTo(7f, 7f, 0f, isMoreThanHalf = true, isPositiveArc = false, x1 = 18.7f, y1 = 14.2f)
        moveTo(12f, 5f); lineTo(15f, 2.5f)
        moveTo(12f, 5f); lineTo(15f, 7.8f)
        moveTo(8.5f, 11.2f); lineTo(9.6f, 10.2f); lineTo(9.6f, 15.2f)
        addCircle(12.8f, 12.7f, 2.1f)
    })

    val VolumeUp = icon("volumeup", stroked = {
        moveTo(4f, 9.5f); lineTo(8f, 9.5f); lineTo(12.5f, 5.5f); lineTo(12.5f, 18.5f)
        lineTo(8f, 14.5f); lineTo(4f, 14.5f); close()
        moveTo(16f, 9.2f); quadTo(18.5f, 12f, 16f, 14.8f)
        moveTo(18.6f, 6.8f); quadTo(22f, 12f, 18.6f, 17.2f)
    })

    val Settings = icon("settings", stroked = {
        moveTo(4f, 7f); lineTo(20f, 7f)
        moveTo(4f, 12f); lineTo(20f, 12f)
        moveTo(4f, 17f); lineTo(20f, 17f)
    }, filled = {
        addCircle(15f, 7f, 2.1f)
        addCircle(8f, 12f, 2.1f)
        addCircle(13f, 17f, 2.1f)
    })

    val Refresh = icon("refresh", stroked = {
        moveTo(19f, 10f); arcTo(7.2f, 7.2f, 0f, isMoreThanHalf = true, isPositiveArc = false, x1 = 19.2f, y1 = 14.2f)
        moveTo(19f, 5.5f); lineTo(19f, 10f); lineTo(14.5f, 10f)
    })

    private fun PathBuilder.addCircle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = cx + r, y1 = cy)
        arcTo(r, r, 0f, isMoreThanHalf = true, isPositiveArc = true, x1 = cx - r, y1 = cy)
        close()
    }
}
