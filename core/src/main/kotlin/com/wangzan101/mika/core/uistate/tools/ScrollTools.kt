package com.wangzan101.mika.core.uistate.tools

import com.wangzan101.mika.core.uistate.ScreenFamily
import com.wangzan101.mika.core.risk.GateTarget
import com.wangzan101.mika.core.uistate.DEFAULT_SWIPE_MS
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.COORD
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.argStr
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.str
import com.wangzan101.mika.core.uistate.toPx
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import com.wangzan101.mika.core.uistate.action
import com.wangzan101.mika.core.uistate.lastOrSnapshot
import com.wangzan101.mika.core.uistate.screen

/** 滑动(横滑可能是「滑动删除」,要按目标判不可逆)。 */
internal class Scroll(f: ScreenFamily) : ScreenTool(f, "scroll") {
    override val verb = Verb.Scroll
    override val batchable = true
    override val routable = f.routable
    override val label = "滚动"
    override val risk = Risk.External
    override val gateTarget = GateTarget.Swipe
    override val showsScreenAfter = true
    override val reportsEffect = true
    override val logged = true
    override val def by lazy { ToolDef(name,
        describe(),
        mapOf(
            "direction" to str("Where the content you want to see is: down = further down the page, up = further up.", listOf("up", "down", "left", "right")),
            "amount" to int("How far, 1-20 (default 3).", 1, 20),
            "distance" to int("Exact finger travel, normalized 1-900 (overrides amount).", 1, 900),
            "durationMs" to int("Gesture duration 50-5000 ms (default 400).", 50, 5000),
            "duration_ms" to int("Alias of durationMs.", 50, 5000),
            "x" to int(COORD, 0, 999), "y" to int(COORD, 0, 999),
        ), listOf("direction")) }

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val dir = a.str("direction")!!
        if (dir !in listOf("up", "down", "left", "right")) throw ArgError("direction", "must be up, down, left or right")
        val amount = a.int("amount", 1, 20) ?: 3
        val x = a.coord("x"); val y = a.coord("y")
        if ((x == null) != (y == null)) throw ArgError("x", "give both x and y or neither")
        val cx = x ?: 500; val cy = y ?: 500
        // direction 是内容移动方向,手指反向滑动。
        val distance = a.int("distance", 1, 900)
        val ms = durationMs(a)
        val dist = distance ?: min(650, amount * 100)
        // direction is where the content goes; the finger travels the opposite way.
        val finger = when (dir) { "up" -> "down"; "down" -> "up"; "left" -> "right"; else -> "left" }
        val (x1, y1, x2, y2) = gestureEndpoints(finger, dist, cx, cy)
        // Default vertical scroll lets the a11y node scroll first; an explicit distance/duration/point
        // is a request for that exact gesture, so it never takes the a11y shortcut.
        val r = if (family.id == "phone" && dir in setOf("up", "down") && x == null && amount == 3 &&
            distance == null && ms == null)
            ctx.action(ctx.screen.scroll(null, null, dir == "down"))
        else swipeNormalized(ctx, x1, y1, x2, y2, ms ?: DEFAULT_SWIPE_MS)
        if (r.content["ok"] != JsonPrimitive(true)) return r
        // 没动(多半到头了)由分发器按实际效果判,结果里另标 atEnd
        val content = r.content + mapOf("direction" to JsonPrimitive(dir), "fingerMoved" to JsonPrimitive(finger))
        return ToolExecution(JsonObject(content), changed = r.changed)
    }

    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("direction")
}

internal class Swipe(f: ScreenFamily) : ScreenTool(f, "swipe") {
    override val verb = Verb.Swipe
    override val batchable = true
    override val routable = f.routable
    override val label = "滑动"
    override val risk = Risk.External
    override val gateTarget = GateTarget.Swipe
    override val showsScreenAfter = true
    override val reportsEffect = true
    override val logged = true
    override val def by lazy { ToolDef(name,
        describe(),
        mapOf(
            "startX" to int(COORD, 0, 999), "startY" to int(COORD, 0, 999),
            "endX" to int(COORD, 0, 999), "endY" to int(COORD, 0, 999),
            "durationMs" to int("Gesture duration 50-5000 ms (default 400).", 50, 5000),
            "duration_ms" to int("Alias of durationMs.", 50, 5000),
            "direction" to str("Finger direction up/down/left/right; alternative to endpoints, with distance and optional center x/y.", listOf("up", "down", "left", "right")),
            "distance" to int("Finger travel with direction, normalized 1-900 (default 300).", 1, 900),
            "x" to int(COORD, 0, 999), "y" to int(COORD, 0, 999),
        ), emptyList()) }

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val ms = durationMs(a) ?: DEFAULT_SWIPE_MS
        val ends = listOf(a.coord("startX"), a.coord("startY"), a.coord("endX"), a.coord("endY"))
        val dir = a.str("direction")
        if (dir != null && dir !in listOf("up", "down", "left", "right"))
            throw ArgError("direction", "must be up, down, left or right")
        val (x1, y1, x2, y2) = when {
            ends.all { it != null } && dir == null -> ends.map { it!! }
            ends.all { it == null } && dir != null -> {
                val x = a.coord("x"); val y = a.coord("y")
                if ((x == null) != (y == null)) throw ArgError("x", "give both x and y or neither")
                gestureEndpoints(dir, a.int("distance", 1, 900) ?: 300, x ?: 500, y ?: 500)
            }
            else -> throw ArgError("startX",
                "give all of startX/startY/endX/endY, or direction (+distance, x, y) instead")
        }
        return swipeNormalized(ctx, x1, y1, x2, y2, ms)
    }
}

private suspend fun swipeNormalized(ctx: ToolContext, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = DEFAULT_SWIPE_MS): ToolExecution {
    val s = ctx.lastOrSnapshot()
    return ctx.action(ctx.screen.swipe(toPx(x1, s.width), toPx(y1, s.height), toPx(x2, s.width), toPx(y2, s.height), durationMs))
}

/** durationMs and its snake_case alias; both given and disagreeing is a named error, never a guess. */
internal fun durationMs(a: Args): Long? {
    val camel = a.int("durationMs", 50, 5000); val snake = a.int("duration_ms", 50, 5000)
    if (camel != null && snake != null && camel != snake)
        throw ArgError("duration_ms", "disagrees with durationMs; give one")
    return (camel ?: snake)?.toLong()
}

/**
 * Endpoints for a finger travelling [distance] normalized units in [finger] direction around
 * ([cx], [cy]), clamped inside 50..949 so the gesture never starts/ends on the very edge
 * (edge starts trigger system gestures). Pure, for tests.
 */
internal fun gestureEndpoints(finger: String, distance: Int, cx: Int, cy: Int): List<Int> {
    val dx = when (finger) { "left" -> -distance; "right" -> distance; else -> 0 }
    val dy = when (finger) { "up" -> -distance; "down" -> distance; else -> 0 }
    fun bound(v: Double) = max(50, min(949, v.roundToInt()))
    return listOf(bound(cx - dx / 2.0), bound(cy - dy / 2.0), bound(cx + dx / 2.0), bound(cy + dy / 2.0))
}
