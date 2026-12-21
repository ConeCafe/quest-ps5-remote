package com.questps5.remote.xr

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Surface
import com.questps5.remote.R

/**
 * Renders the crisp 1280x720 3D OpenXR Quad UI (Launcher menu & in-cinema control bar)
 * directly onto the OpenXR Android Surface Swapchain, with Quest Touch Plus laser pointer hit-testing.
 */
class XrHudRenderer {

    data class HudButton(
        val id: String,
        val label: String,
        val rect: RectF,
        val bgColor: Int
    )

    data class HudModel(
        val streaming: Boolean,
        val consoleName: String,
        val consoleIp: String,
        val hasPairedConsole: Boolean,
        val presetLabel: String,
        val statusLine: String,
        val statsLine: String,
        val screenWidthMeters: Float,
        val screenCurvature: Float,
        val passthroughOpacity: Float,
        val hapticsEnabled: Boolean,
        val pointerU: Float,
        val pointerV: Float
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9BA7B4")
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val ptrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#58A6FF")
    }

    @Volatile
    private var currentButtons: List<HudButton> = emptyList()

    fun hitTest(u: Float, v: Float): String? {
        if (u < 0f || v < 0f) return null
        val x = u * WIDTH
        val y = v * HEIGHT
        return currentButtons.firstOrNull { it.rect.contains(x, y) }?.id
    }

    fun render(ctx: Context, surface: Surface, model: HudModel) {
        if (!surface.isValid) return
        val canvas: Canvas = try {
            surface.lockHardwareCanvas()
        } catch (_: Exception) {
            try {
                surface.lockCanvas(null)
            } catch (_: Exception) {
                return
            }
        }
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val buttons = if (model.streaming) buildCinemaBarButtons(ctx, model) else buildLauncherButtons(ctx, model)
            currentButtons = buttons

            val ptrX = if (model.pointerU in 0f..1f) model.pointerU * WIDTH else -1f
            val ptrY = if (model.pointerV in 0f..1f) model.pointerV * HEIGHT else -1f

            if (model.streaming) {
                drawCinemaPanel(ctx, canvas, model, buttons, ptrX, ptrY)
            } else {
                drawLauncherPanel(ctx, canvas, model, buttons, ptrX, ptrY)
            }

            if (ptrX >= 0f && ptrY >= 0f) {
                ptrPaint.color = Color.WHITE
                canvas.drawCircle(ptrX, ptrY, 11f, ptrPaint)
                ptrPaint.color = Color.parseColor("#58A6FF")
                canvas.drawCircle(ptrX, ptrY, 7f, ptrPaint)
            }
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }
    }

    private fun buildLauncherButtons(ctx: Context, m: HudModel): List<HudButton> {
        val list = ArrayList<HudButton>()
        // Top-right instant language switcher (EN / ES)
        list.add(HudButton("toggle_lang", ctx.getString(R.string.lang_current_badge), RectF(1010f, 56f, 1200f, 124f), Color.parseColor("#30363D")))

        if (m.hasPairedConsole) {
            list.add(HudButton("connect", ctx.getString(R.string.xr_btn_connect_3d, m.consoleName), RectF(80f, 220f, 760f, 330f), Color.parseColor("#1F6FEB")))
            list.add(HudButton("wake", ctx.getString(R.string.xr_btn_wake), RectF(790f, 220f, 1200f, 330f), Color.parseColor("#238636")))
        } else {
            list.add(HudButton("pair", ctx.getString(R.string.xr_btn_pair_pin), RectF(80f, 220f, 760f, 330f), Color.parseColor("#238636")))
        }
        list.add(HudButton("preset", ctx.getString(R.string.xr_btn_quality, m.presetLabel), RectF(80f, 360f, 760f, 450f), Color.parseColor("#21262D")))
        list.add(HudButton("pair", ctx.getString(R.string.xr_btn_pair_settings), RectF(790f, 360f, 1200f, 450f), Color.parseColor("#30363D")))

        // Cinema preview controls
        list.add(HudButton("pt_down", ctx.getString(R.string.xr_btn_pt_down), RectF(80f, 480f, 330f, 560f), Color.parseColor("#21262D")))
        list.add(HudButton("pt_up", ctx.getString(R.string.xr_btn_pt_up), RectF(350f, 480f, 600f, 560f), Color.parseColor("#21262D")))
        list.add(HudButton("recenter", ctx.getString(R.string.xr_btn_recenter), RectF(630f, 480f, 900f, 560f), Color.parseColor("#30363D")))
        list.add(HudButton("exit", ctx.getString(R.string.xr_btn_exit), RectF(930f, 480f, 1200f, 560f), Color.parseColor("#8E2424")))
        return list
    }

    private fun buildCinemaBarButtons(ctx: Context, m: HudModel): List<HudButton> = listOf(
        // Row 1: PS5 quick buttons
        HudButton("touchpad", ctx.getString(R.string.xr_btn_touchpad), RectF(60f, 190f, 280f, 290f), Color.parseColor("#238636")),
        HudButton("ps_btn", ctx.getString(R.string.xr_btn_ps), RectF(300f, 190f, 500f, 290f), Color.parseColor("#1F6FEB")),
        HudButton("idr", ctx.getString(R.string.xr_btn_keyframe), RectF(520f, 190f, 720f, 290f), Color.parseColor("#30363D")),
        HudButton("recenter", ctx.getString(R.string.xr_btn_recenter), RectF(740f, 190f, 960f, 290f), Color.parseColor("#30363D")),
        HudButton("hide_hud", ctx.getString(R.string.xr_btn_hide_hud), RectF(980f, 190f, 1220f, 290f), Color.parseColor("#21262D")),

        // Row 2: 3D Cinema screen & Passthrough sliders
        HudButton("size_down", ctx.getString(R.string.xr_btn_size_down), RectF(60f, 320f, 240f, 420f), Color.parseColor("#21262D")),
        HudButton("size_up", ctx.getString(R.string.xr_btn_size_up), RectF(255f, 320f, 435f, 420f), Color.parseColor("#21262D")),
        HudButton("curve_down", ctx.getString(R.string.xr_btn_curve_down), RectF(460f, 320f, 625f, 420f), Color.parseColor("#21262D")),
        HudButton("curve_up", ctx.getString(R.string.xr_btn_curve_up), RectF(640f, 320f, 805f, 420f), Color.parseColor("#21262D")),
        HudButton("pt_down", ctx.getString(R.string.xr_btn_room_down), RectF(830f, 320f, 995f, 420f), Color.parseColor("#21262D")),
        HudButton("pt_up", ctx.getString(R.string.xr_btn_room_up), RectF(1010f, 320f, 1220f, 420f), Color.parseColor("#21262D")),

        // Row 3: Vibration toggle & Disconnect
        HudButton(
            "toggle_haptics",
            ctx.getString(if (m.hapticsEnabled) R.string.xr_btn_haptics_on else R.string.xr_btn_haptics_off),
            RectF(60f, 455f, 380f, 555f),
            if (m.hapticsEnabled) Color.parseColor("#238636") else Color.parseColor("#30363D")
        ),
        HudButton("disconnect", ctx.getString(R.string.xr_btn_disconnect_menu), RectF(410f, 455f, 1220f, 555f), Color.parseColor("#A4262C"))
    )

    private fun drawLauncherPanel(ctx: Context, c: Canvas, m: HudModel, buttons: List<HudButton>, px: Float, py: Float) {
        bgPaint.color = Color.argb(235, 13, 17, 23)
        val panel = RectF(20f, 20f, WIDTH - 20f, HEIGHT - 20f)
        c.drawRoundRect(panel, 32f, 32f, bgPaint)
        borderPaint.color = Color.parseColor("#30363D")
        c.drawRoundRect(panel, 32f, 32f, borderPaint)

        textPaint.textSize = 48f
        textPaint.textAlign = Paint.Align.LEFT
        c.drawText(ctx.getString(R.string.xr_title), 80f, 108f, textPaint)

        subPaint.textSize = 26f
        val consoleDesc = if (m.hasPairedConsole) {
            "${m.consoleName} (${m.consoleIp})"
        } else {
            ctx.getString(R.string.xr_console_unpaired)
        }
        c.drawText(
            ctx.getString(R.string.xr_console_summary, consoleDesc, (m.passthroughOpacity * 100).toInt()),
            80f, 160f, subPaint
        )

        drawButtons(c, buttons, px, py)

        subPaint.textSize = 24f
        c.drawText(m.statusLine, 80f, 625f, subPaint)
        subPaint.textSize = 20f
        c.drawText(ctx.getString(R.string.xr_hint_launcher), 80f, 668f, subPaint)
    }

    private fun drawCinemaPanel(ctx: Context, c: Canvas, m: HudModel, buttons: List<HudButton>, px: Float, py: Float) {
        bgPaint.color = Color.argb(220, 13, 17, 23)
        val panel = RectF(20f, 40f, WIDTH - 20f, HEIGHT - 40f)
        c.drawRoundRect(panel, 28f, 28f, bgPaint)
        borderPaint.color = Color.parseColor("#58A6FF")
        c.drawRoundRect(panel, 28f, 28f, borderPaint)

        textPaint.textSize = 34f
        textPaint.textAlign = Paint.Align.LEFT
        c.drawText(m.statsLine.ifEmpty { m.statusLine }, 60f, 112f, textPaint)

        subPaint.textSize = 24f
        val inches = (m.screenWidthMeters * 45.2f).toInt()
        c.drawText(
            ctx.getString(
                R.string.xr_cinema_metrics,
                inches,
                (m.screenCurvature * 100).toInt(),
                (m.passthroughOpacity * 100).toInt()
            ),
            60f, 154f, subPaint
        )

        drawButtons(c, buttons, px, py)

        subPaint.textSize = 21f
        c.drawText(ctx.getString(R.string.xr_hint_cinema), 60f, 620f, subPaint)
    }

    private fun drawButtons(c: Canvas, buttons: List<HudButton>, px: Float, py: Float) {
        for (b in buttons) {
            val hovered = px >= 0f && py >= 0f && b.rect.contains(px, py)
            bgPaint.color = if (hovered) brighten(b.bgColor) else b.bgColor
            c.drawRoundRect(b.rect, 18f, 18f, bgPaint)
            if (hovered) {
                borderPaint.color = Color.WHITE
                c.drawRoundRect(b.rect, 18f, 18f, borderPaint)
            }
            textPaint.textSize = 26f
            textPaint.textAlign = Paint.Align.CENTER
            val cy = b.rect.centerY() - ((textPaint.descent() + textPaint.ascent()) / 2f)
            c.drawText(b.label, b.rect.centerX(), cy, textPaint)
        }
    }

    private fun brighten(color: Int): Int {
        val r = (Color.red(color) + 38).coerceAtMost(255)
        val g = (Color.green(color) + 38).coerceAtMost(255)
        val b = (Color.blue(color) + 38).coerceAtMost(255)
        return Color.rgb(r, g, b)
    }

    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
    }
}
