package com.wangzan101.mika.wemika

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.PhoneOcr
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.ScreenReader
import com.wangzan101.mika.core.screen.uistate.VisibleTextLine
import com.wangzan101.mika.core.screen.uistate.normalize
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class WemikaMomentPost(
    val date: String?, val title: String, val kind: String, val liked: Boolean? = null,
    val publishedTime: String? = null, val complete: Boolean = true,
    val mediaSource: String? = null,
    val visualKey: String? = null,
)

internal enum class WemikaMomentsCoverage { SelectedPost, VisibleEnd, Partial }
internal enum class WemikaMomentsLikeOutcome { LikedNow, AlreadyLiked }

internal data class WemikaMomentsCapture(
    val posts: List<WemikaMomentPost>,
    val pages: Int,
    val coverage: WemikaMomentsCoverage,
    val likeOutcome: WemikaMomentsLikeOutcome? = null,
)

private const val MAIN = Display.DEFAULT_DISPLAY
private const val TAG = "WeMikaMoments"
private const val MAX_TIMELINE_PAGES = 8
private val captureLock = Mutex()
private val minuteOfDay = DateTimeFormatter.ofPattern("HH:mm")
private val detailDate = Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日(\\d{1,2}):(\\d{2})")
private val groupedTimelineDate = Regex("(\\d{1,2})\\s+(\\d{1,2})\\s*月")
private val joinedTimelineDate = Regex("(\\d{2,4})月")
private val timelineDay = Regex("\\d{1,2}")
private val timelineMonth = Regex("([1-9]|1[0-2])月")
private val videoTimelineSource = Regex("(.{1,90})的(?:视频|影片|視頻)")
private val videoDetailSource = Regex("(?:视频号|視頻號)\\s*[·•・.]\\s*(.{1,90})")
private val timelineYear = Regex("(\\d{4})年")
private val website = Regex("(?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(?:/[^\\s]*)?")
private val endOfTimeline = Regex("(?:朋友|对方|對方)?[仅僅]展示.*(?:朋友圈|動態|动态)[。.]?|(?:没有更多|沒有更多|已显示全部|已顯示全部)(?:朋友圈|内容|內容|动态|動態)[。.]?")
private val spaces = Regex("\\s+")
private val trailingEllipsis = Regex("(?:\\.{2,}|[…⋯‥])+$")
private val detailLabels = setOf("详情", "詳情", "Details")
private val commentLabels = setOf("评论", "評論", "Comment")
private val likeLabels = setOf("赞", "讚", "Like")
private val likedLabels = setOf("取消", "取消赞", "取消讚", "Unlike")
private val menuLabels = setOf("", "更多", "操作", "评论", "評論", "More", "··", "••", "…")

/** Only operates on the selected WeChat view and archives text evidence from the visible screen. */
internal suspend fun captureWemikaMoments(app: MikaApp, contact: String, requestLike: Boolean): WemikaMomentsCapture =
    captureLock.withLock {
        val target = clean(contact)
        require(target.isNotEmpty()) { "请先填写微信联系人名称" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "朋友圈读取需要 Android 11 或更新版本" }
        val service = checkNotNull(ScreenAccessibility.instance.value) { "请先在系统设置中开启 WeMika 无障碍服务" }
        val ready = withTimeoutOrNull(25_000) {
            while (wechatWindows(app, service) == null) delay(160)
            true
        }
        check(ready == true) { "请从最近任务切回已选中的微信朋友圈" }

        val (initial, detail, timeline) = readInitialView(app, service, target, requestLike)
        if (detail == null) {
            check(!requestLike) { "请先打开该联系人的一条朋友圈详情，再确认点赞" }
            val verified = checkNotNull(timeline) { "请打开该联系人的个人朋友圈顶部，核对可见姓名后重试" }
            return@withLock readTimeline(app, service, initial, target, verified)
        }

        var frame = initial
        var menu = findLikeMenu(frame, detail)
        if (menu == null) {
            frame = openLikeMenu(app, service, frame, detail) ?: run {
                check(!requestLike) { "未能确认这条朋友圈的点赞菜单" }
                return@withLock selectedPost(detail.post)
            }
            menu = findLikeMenu(frame, detail)
        }
        if (!requestLike) return@withLock selectedPost(detail.post.copy(liked = menu?.liked))
        val action = checkNotNull(menu) { "未能确认这条朋友圈的点赞状态" }
        if (action.liked) return@withLock selectedPost(detail.post.copy(liked = true), WemikaMomentsLikeOutcome.AlreadyLiked)
        check(tap(app, service, frame, action.label.x, action.label.y)) { "未能在已验证的菜单中点击赞" }

        // Never retry the mutation. Reopening the menu is only to verify the resulting state.
        delay(420)
        frame = readMoments(app, service, target)
        menu = findLikeMenu(frame, detail)
        if (menu == null) {
            val after = parseDetail(frame, target)
            val verified = after?.takeIf { sameDetail(it, detail) && frame.windowId == initial.windowId }
            if (verified != null) menu = openLikeMenu(app, service, frame, verified)?.let { findLikeMenu(it, verified) }
        }
        check(menu?.liked == true) { "已点击赞，但微信界面未能验证点赞结果，请在详情中核对" }
        selectedPost(detail.post.copy(liked = true), WemikaMomentsLikeOutcome.LikedNow)
    }

private fun selectedPost(post: WemikaMomentPost, likeOutcome: WemikaMomentsLikeOutcome? = null) =
    WemikaMomentsCapture(listOf(post), pages = 1, coverage = WemikaMomentsCoverage.SelectedPost, likeOutcome = likeOutcome)

private data class Line(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2
}

private data class Frame(
    val lines: List<Line>, val controls: List<Line>, val dots: List<Pair<Int, Int>>, val width: Int, val height: Int,
    val windowId: Int, val generation: Long, val menuBands: List<IntRange>,
    val treeLines: Int, val ocrLines: Int, val sidebarLines: Int, val anchorLines: Int,
    val timelineCards: List<TimelineCard>, val segmentedDates: List<TimelineDate>,
    val composerSurface: Boolean,
    val detailCaptionPixels: IntArray,
    val menuHearts: Map<IntRange, Boolean>,
    val rowKeys: Map<Int, String> = emptyMap(),
)

private data class Detail(
    val target: String, val stamp: LocalDateTime, val dateLine: Line, val post: WemikaMomentPost, val windowId: Int,
    val captionPixels: IntArray,
)

private data class LikeMenu(val label: Line, val liked: Boolean)

private data class InitialView(val frame: Frame, val detail: Detail?, val timeline: TimelinePage?)

private class MomentsPageChanging : IllegalStateException("微信页面仍在切换，请回到目标朋友圈后重试")

private fun wechatWindows(app: MikaApp, service: ScreenAccessibility): List<AccessibilityWindowInfo>? {
    check(ScreenAccessibility.instance.value === service) { "WeMika 无障碍服务已断开" }
    check(!FeatureFlags.get(app).quitRequested() && !MikaPause.get(app).paused()) { "WeMika 已暂停" }
    check(app.getSystemService(PowerManager::class.java).isInteractive &&
        !app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "请保持手机亮屏并解锁" }
    check(app.appAccess.current().denial(WECHAT_NOTIFICATION_PACKAGE) == null) { "微信访问已关闭" }
    val windows = service.windowsOn(MAIN).filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        .sortedByDescending { it.layer }.mapNotNull { window ->
            window.root?.packageName?.toString()?.let { window to it }
        }
    if (windows.firstOrNull()?.second != WECHAT_NOTIFICATION_PACKAGE ||
        service.rootInActiveWindow?.packageName?.toString() != WECHAT_NOTIFICATION_PACKAGE) return null
    return windows.filter { it.second == WECHAT_NOTIFICATION_PACKAGE }.map { it.first }
        .sortedByDescending { window -> Rect().let { window.getBoundsInScreen(it); it.width().toLong() * it.height() } }
        .takeIf { it.isNotEmpty() }
}

private suspend fun readInitialView(app: MikaApp, service: ScreenAccessibility, target: String, requestLike: Boolean): InitialView {
    var latest: InitialView? = null
    repeat(3) { attempt ->
        val frame = try {
            readMoments(app, service, target, readingTimeline = !requestLike)
        } catch (_: MomentsPageChanging) {
            Log.i(TAG, "stage=initial reason=transition attempt=${attempt + 1}")
            delay(450)
            return@repeat
        }
        val detail = parseDetail(frame, target)
        val page = if (detail == null && !requestLike) parseTimeline(frame, target) else null
        val owner = timelineOwner(frame.lines, target)
        Log.i(TAG, "stage=initial attempt=${attempt + 1} tree=${frame.treeLines} ocr=${frame.ocrLines} " +
            "sidebar=${frame.sidebarLines} anchorOcr=${frame.anchorLines} owner=${owner != null || frame.hasAuthor(target)} " +
            "cover=${owner == TimelineOwner.Cover} header=${frame.hasDetailHeader()} detail=${detail != null} " +
            "dates=${timelineDates(frame).size} rows=${page?.rows?.size ?: 0} " +
            "segmented=${frame.segmentedDates.size} dots=${frame.dots.isNotEmpty()} " +
            "stamp=${frame.lines.any(::isDetailStamp)} composer=${frame.hasDetailComposer()}")
        val observation = InitialView(frame, detail, page?.takeIf { it.rows.isNotEmpty() })
        if (detail != null || observation.timeline != null) return observation
        latest = observation
        if (attempt < 2) delay(475)
    }
    Log.i(TAG, "stage=stop reason=initial_unverified")
    return latest ?: throw MomentsPageChanging()
}

private suspend fun readMoments(
    app: MikaApp, service: ScreenAccessibility, target: String? = null, readingTimeline: Boolean = false,
): Frame {
    repeat(4) { attempt ->
        try {
            return readMomentFrame(app, service, target, readingTimeline)
        } catch (e: MomentsPageChanging) {
            if (attempt == 3) throw e
            delay(400)
        }
    }
    throw MomentsPageChanging()
}

private suspend fun readMomentFrame(app: MikaApp, service: ScreenAccessibility, target: String?, readingTimeline: Boolean): Frame {
    val windows = wechatWindows(app, service) ?: throw MomentsPageChanging()
    val windowId = windows.first().id
    val generation = ScreenAccessibility.windowGeneration()
    val shot = service.takeMainScreenshot() as? ScreenAccessibility.MainShot.Ok ?: error("无法读取微信屏幕")
    val bitmap = shot.bitmap
    try {
        val width = bitmap.width
        val height = bitmap.height
        val visibleSamples = (1..9).sumOf { row -> (1..9).count { column ->
            val rgb = bitmap.getPixel(width * column / 10, height * row / 10)
            ((rgb shr 16) and 255) + ((rgb shr 8) and 255) + (rgb and 255) >= 36
        } }
        check(visibleSamples >= 8) { "微信当前页面不可截图" }
        if (!currentWindow(app, service, windowId, generation)) throw MomentsPageChanging()
        val dots = visibleMenuDots(bitmap)
        val menuBands = visibleMenuBands(bitmap, dots)
        val entries = ScreenReader.read(windows, width, height).entries
        val text = entries.filterNot { it.element.secret }.mapNotNull { line(it.element.name, it.element.bounds) }
        val controls = entries.filter { it.element.clickable && !it.element.secret }
            .mapNotNull { line(it.element.name, it.element.bounds, allowEmpty = true) }
        val full = recognize(bitmap.copy(Bitmap.Config.ARGB_8888, false), 4_500).mapNotNull { line(it.text, it.bounds) }
        val base = text + full
        val toolbar = if (target != null && base.none(::detailHeader) &&
            (!readingTimeline || timelineOwner(base, target) == null)) {
            recognizeRegion(bitmap, 248, 18, 752, 106, scale = 2)
        } else emptyList()
        val visible = base + toolbar
        val detail = visible.any(::detailHeader)
        val sidebar = if (readingTimeline && !detail) {
            if (!currentWindow(app, service, windowId, generation)) throw MomentsPageChanging()
            recognizeRegion(bitmap, 0, 100, 188, 940)
        } else emptyList()
        val cards = if (readingTimeline && !detail) timelineCards(bitmap) else emptyList()
        val segmented = if (cards.any { it.stamp != null }) recognizeTimelineStamps(bitmap, cards) else emptyList()
        val anchors = when {
            target == null -> emptyList()
            (!readingTimeline || detail) && visible.none { it.text == target && it.y in 90..410 } ->
                recognizeRegion(bitmap, 95, 78, 655, 450)
            readingTimeline && !detail && timelineOwner(visible, target) == null ->
                recognizeRegion(bitmap, 235, 28, 810, 535)
            else -> emptyList()
        }
        val detailFields = if (target != null && (!readingTimeline || detail)) {
            readDetailFields(bitmap, visible, dots, menuBands)
        } else emptyList()
        if (!currentWindow(app, service, windowId, generation)) throw MomentsPageChanging()
        val frame = Frame((text + sidebar + anchors + toolbar + detailFields + full).distinctBy { Triple(it.text, it.x / 12, it.y / 12) },
            controls, dots, width, height, windowId, generation, menuBands, text.size, full.size, sidebar.size,
            anchors.size + toolbar.size, cards, segmented, visibleComposerSurface(bitmap),
            if (!readingTimeline || detail) detailCaptionPixels(bitmap) else IntArray(0),
            menuBands.mapNotNull { band -> visibleMenuHeart(bitmap, band)?.let { band to it } }.toMap())
        return if (readingTimeline && !detail) frame.copy(rowKeys = timelineVisualKeys(bitmap, frame)) else frame
    } finally {
        bitmap.recycle()
    }
}

private suspend fun readDetailFields(
    bitmap: Bitmap, lines: List<Line>, dots: List<Pair<Int, Int>>, menuBands: List<IntRange>,
): List<Line> = buildList {
    val rows = dots.map { it.second }
    val dot = rows.takeIf { it.isNotEmpty() && it.max() - it.min() <= 20 }?.average()?.toInt()
    if (dot != null && lines.none(::isDetailStamp)) {
        addAll(recognizeRegion(bitmap, 100, dot - 22, 665, dot + 22, scale = 2))
    }
    if (lines.none(::isDetailComposer)) {
        addAll(recognizeRegion(bitmap, 35, 840, 490, 955, scale = 2))
    }
    val popup = menuBands.firstOrNull { dot != null && abs((it.first + it.last) / 2 - dot) <= 35 }
    if (popup != null) {
        addAll(recognizeRegion(bitmap, 518, popup.first + 3, 648, popup.last - 3, scale = 3, lightText = true))
        addAll(recognizeRegion(bitmap, 721, popup.first + 3, 841, popup.last - 3, scale = 3, lightText = true))
    }
}

private suspend fun recognize(bitmap: Bitmap, timeoutMs: Long): List<VisibleTextLine> = try {
    withTimeoutOrNull(timeoutMs) { PhoneOcr.read(bitmap) }.orEmpty()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    emptyList()
}

private suspend fun recognizeRegion(
    bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int, scale: Int = 1, lightText: Boolean = false,
): List<Line> {
    val x = bitmap.width * left / 999
    val y = bitmap.height * top / 999
    val width = bitmap.width * right / 999 - x
    val height = bitmap.height * bottom / 999 - y
    var region = Bitmap.createBitmap(bitmap, x, y, width, height)
    if (lightText) {
        val pixels = IntArray(width * height)
        region.getPixels(pixels, 0, width, 0, 0, width, height)
        for (index in pixels.indices) {
            val color = pixels[index]
            pixels[index] = if (minOf(Color.red(color), Color.green(color), Color.blue(color)) >= 150)
                Color.BLACK else Color.WHITE
        }
        region.recycle()
        region = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
    val input = if (scale == 1) region else Bitmap.createScaledBitmap(region, width * scale, height * scale, true).also { region.recycle() }
    return recognize(input, 3_200).mapNotNull { result ->
        if (result.bounds.size != 4) return@mapNotNull null
        val bounds = result.bounds.mapIndexed { index, value ->
            if (index % 2 == 0) normalize(x + value * (width - 1) / 999, bitmap.width)
            else normalize(y + value * (height - 1) / 999, bitmap.height)
        }
        line(result.text, bounds)
    }
}

/** Identify the two-action dark popup immediately left of a verified dots button. */
private fun visibleMenuBands(bitmap: Bitmap, dots: List<Pair<Int, Int>>): List<IntRange> {
    fun dark(x: Int, y: Int): Boolean {
        val rgb = bitmap.getPixel(x * (bitmap.width - 1) / 999, y * (bitmap.height - 1) / 999)
        val r = rgb shr 16 and 255
        val g = rgb shr 8 and 255
        val b = rgb and 255
        return r in 45..100 && abs(r - g) <= 8 && abs(r - b) <= 8
    }
    return dots.distinctBy { it.second / 10 }.mapNotNull { (_, y) ->
        val rows = (y - 45..y + 28).filter { row -> listOf(425, 627, 842).all { dark(it, row) } }
        if (rows.size >= 18 && rows.last() - rows.first() <= 57) rows.first()..rows.last() else null
    }
}

/** On the verified two-action menu, the heart is either a white outline or filled red. */
private fun visibleMenuHeart(bitmap: Bitmap, band: IntRange): Boolean? {
    val rows = band.first + 6..band.last - 6
    var red = 0
    var white = 0
    var outlineColumns = 0
    for (x in 448..520) {
        var hasOutline = false
        for (y in rows) {
            val color = pixel(bitmap, x, y)
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            if (r >= 165 && r - g >= 65 && r - b >= 55) red++
            if (x >= 473 && minOf(r, g, b) >= 170) {
                hasOutline = true
                white++
            }
        }
        if (hasOutline) outlineColumns++
    }
    val center = Color.red(pixel(bitmap, 498, (band.first + band.last) / 2))
    return when {
        red >= 160 && outlineColumns < 15 -> true
        red <= 4 && white >= 75 && outlineColumns >= 30 && center in 45..100 -> false
        else -> null
    }
}

/** The same two blue dots span multiple rows of the button on the observed detail layout. */
private fun visibleMenuDots(bitmap: Bitmap): List<Pair<Int, Int>> {
    val width = bitmap.width - 1
    val height = bitmap.height - 1
    val centers = mutableListOf<Pair<Int, Int>>()
    for (y in 110..700) {
        val segments = mutableListOf<IntRange>()
        var start = -1
        for (x in 885..970) {
            val pixel = bitmap.getPixel(x * width / 999, y * height / 999)
            val red = (pixel shr 16) and 255
            val green = (pixel shr 8) and 255
            val blue = pixel and 255
            val matches = x < 970 && red in 45..160 && green - red in 8..45 && blue - green in 20..65
            if (matches && start < 0) start = x
            if (!matches && start >= 0) {
                segments += start until x
                start = -1
            }
        }
        if (segments.size == 2 && segments.all { it.last - it.first in 4..14 } &&
            segments[1].first - segments[0].last in 5..22) {
            centers += (segments[0].first + segments[1].last) / 2 to y
        }
    }
    return centers.filter { (x, y) -> centers.count { abs(it.first - x) <= 3 && abs(it.second - y) <= 3 } >= 3 }
}

private fun line(text: String, bounds: List<Int>, allowEmpty: Boolean = false): Line? {
    if (bounds.size != 4) return null
    val value = clean(text)
    if ((!allowEmpty && value.isBlank()) || bounds[0] >= bounds[2] || bounds[1] >= bounds[3]) return null
    return Line(value, bounds[0], bounds[1], bounds[2], bounds[3])
}

private fun clean(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
private fun compact(text: String): String = clean(text).replace(spaces, "")

// OCR sometimes includes the outline icon in the same line as its button text.
private fun menuControlText(text: String): String = compact(text).trimStart('口', '囗', '□', '○', '♡', '♥', '❤', '\uFE0F')

private fun detailHeader(line: Line) = compact(line.text) in detailLabels && line.x in 245..755 && line.y in 20..106
private fun Frame.hasDetailHeader() = lines.any(::detailHeader)
private fun Frame.hasAuthor(target: String) = lines.any { it.text == target && it.left < 560 && it.y in 90..410 }
private fun isDetailStamp(line: Line) = line.x <= 670 && detailDate.matches(compact(line.text))
private val composerLabels = listOf("发表评论", "發表評論", "Comment")
private fun isDetailComposer(line: Line) = line.y >= 760 && composerLabels.any { compact(line.text).startsWith(it) }
private fun Frame.hasDetailComposer() = composerSurface || lines.any(::isDetailComposer)

private fun detailCaptionPixels(bitmap: Bitmap) = IntArray(32 * 14) { index ->
    pixel(bitmap, 158 + index % 32 * 23, 135 + index / 32 * 8)
}

private fun sameDetailCaption(first: IntArray, second: IntArray): Boolean = first.size == second.size &&
    first.count { Color.red(it) < 170 } >= 12 && first.contentEquals(second)

private fun sameDetail(first: Detail, second: Detail): Boolean = first.target == second.target &&
    first.stamp == second.stamp && (sameTitle(first.post.title, second.post.title) ||
        sameDetailCaption(first.captionPixels, second.captionPixels))

/** The white comment field, darker footer, and disabled send button form a distinct composer on this layout. */
private fun visibleComposerSurface(bitmap: Bitmap): Boolean {
    fun shade(x: Int, y: Int, range: IntRange): Boolean {
        val sample = pixel(bitmap, x, y)
        val red = Color.red(sample)
        return red in range && abs(red - Color.green(sample)) <= 3 && abs(red - Color.blue(sample)) <= 3
    }
    return listOf(899, 912, 925).all { y ->
        shade(23, y, 240..251) && listOf(320, 480).all { shade(it, y, 253..255) } &&
            shade(851, y, 223..240) && shade(953, y, 223..240)
    } && shade(23, 868, 253..255) && shade(320, 936, 240..251)
}

private fun parseDetail(frame: Frame, target: String): Detail? {
    if (!frame.hasDetailComposer()) return null
    val author = frame.lines.filter { it.text == target && it.left < 560 && it.y in 90..410 }.minByOrNull { it.y } ?: return null
    val dated = frame.lines.mapNotNull { line ->
        val values = detailDate.matchEntire(compact(line.text))?.groupValues?.drop(1)?.map(String::toInt)
        if (values == null || line.x > 670 || line.y <= author.y + 20) null else
            runCatching { LocalDateTime.of(values[0], values[1], values[2], values[3], values[4]) }.getOrNull()?.let { line to it }
    }.distinctBy { it.second }.singleOrNull() ?: return null
    // The date-row action anchor also identifies the detail layout when the toolbar is unreadable.
    if (!frame.hasDetailHeader() && frame.dots.none { abs(it.second - dated.first.y) <= 18 }) return null
    val parts = frame.lines.filter { it.y > author.y + 13 && it.y < dated.first.y - 8 && it.left >= 90 }
        .sortedBy { it.y }
    val caption = parts.firstOrNull { usableTitle(it.text) }?.text ?: return null
    val mediaSource = mediaSource(parts, videoDetailSource)
    val post = WemikaMomentPost(
        dated.second.toLocalDate().toString(), caption.take(500), momentKind(parts, caption),
        publishedTime = dated.second.format(minuteOfDay), complete = titleComplete(caption), mediaSource = mediaSource,
    )
    return Detail(target, dated.second, dated.first, post, frame.windowId, frame.detailCaptionPixels)
}

private fun usableTitle(text: String) = text.isNotBlank() && text !in (commentLabels + likeLabels + likedLabels) &&
    !text.startsWith("公众号") && !text.startsWith("公眾號") && !text.startsWith("视频号") && !text.startsWith("視頻號") &&
    !website.matches(compact(text)) && !endOfTimeline.matches(compact(text))

private fun titleComplete(text: String) = text.length <= 500 && !trailingEllipsis.containsMatchIn(text)

private fun mediaSource(parts: List<Line>, label: Regex): String? = parts.mapNotNull { part ->
    label.matchEntire(part.text)?.groupValues?.get(1)?.let(::clean)?.takeIf { it.isNotEmpty() && titleComplete(it) }
}.distinctBy(::compact).singleOrNull()

private fun momentKind(parts: List<Line>, title: String): String = when {
    parts.any { website.matches(compact(it.text)) || it.text.startsWith("公众号") || it.text.startsWith("公眾號") } -> "link"
    parts.any { it.text.startsWith("视频号") || it.text.startsWith("視頻號") || it.text.endsWith("的视频") || it.text.endsWith("的影片") } -> "video"
    title == "图片" || title == "圖片" -> "photo"
    title == "视频" || title == "影片" -> "video"
    else -> "text"
}

private data class TimelineDate(val marker: Line, val day: Int, val month: Int)
private data class StampGeometry(val day: List<Rect>, val month: List<Rect>, val marker: Line)
private data class TimelineCard(val top: Int, val bottom: Int, val fingerprint: IntArray, val stamp: StampGeometry?)
private data class TimelineRow(
    val day: Int, val month: Int, val explicitYear: Int?, val y: Int, val post: WemikaMomentPost, val card: TimelineCard?,
)
private data class TimelinePage(val rows: List<TimelineRow>, val hasCover: Boolean, val hasEnd: Boolean)

private fun pixel(bitmap: Bitmap, x: Int, y: Int): Int =
    bitmap.getPixel(x * (bitmap.width - 1) / 999, y * (bitmap.height - 1) / 999)

/** Picture/link cards have a wide, uninterrupted gray background at both edges on the observed layout. */
private fun timelineCards(bitmap: Bitmap): List<TimelineCard> {
    val output = mutableListOf<TimelineCard>()
    var start: Int? = null
    for (y in 139..944) {
        val sample = pixel(bitmap, 214, y)
        val value = Color.red(sample)
        val gray = y < 944 && value in 242..249 && Color.green(sample) == value && Color.blue(sample) == value &&
            pixel(bitmap, 218, y) == sample && pixel(bitmap, 949, y) == sample && pixel(bitmap, 953, y) == sample
        if (gray && start == null) start = y
        if (!gray) {
            val top = start
            start = null
            if (top != null && top > 139 && y < 944 && y - top >= 26) {
                val stamp = stampGeometry(bitmap, top)
                output += TimelineCard(top, y - 1, cardFingerprint(bitmap, top, y - 1), stamp)
            }
        }
    }
    return output
}

private fun cardFingerprint(bitmap: Bitmap, top: Int, bottom: Int): IntArray = IntArray(24 * 16) { index ->
    val column = index % 24
    val row = index / 24
    var luminance = 0
    for (dx in 1..3) for (dy in 1..3) {
        val x = 230 + (4 * column + dx) * 690 / 96
        val y = top + (4 * row + dy) * (bottom + 1 - top) / 64
        val sample = pixel(bitmap, x, y)
        luminance += (Color.red(sample) * 3 + Color.green(sample) * 6 + Color.blue(sample)) / 10
    }
    luminance / 9
}

/** Store a local grayscale sample, independent of OCR output and viewport translation. */
private fun timelineVisualKeys(bitmap: Bitmap, frame: Frame): Map<Int, String> = timelineDates(frame).mapNotNull { date ->
    val marker = date.marker
    val card = frame.timelineCards.singleOrNull { marker.y in it.top + 3..it.top + 37 }
    val top = marker.top - 6
    val pixels = card?.fingerprint ?: if (top in 130..848) cardFingerprint(bitmap, top, top + 84) else return@mapNotNull null
    if (pixels.count { it < 210 } < 18) return@mapNotNull null
    val sample = ByteArray(pixels.size) { pixels[it].toByte() }
    marker.y to Base64.getEncoder().withoutPadding().encodeToString(sample)
}.toMap()

internal fun sameWemikaVisualKey(first: String?, second: String?): Boolean {
    if (first == null || second == null) return false
    val decoder = Base64.getDecoder()
    val a = runCatching { decoder.decode(first) }.getOrNull() ?: return false
    val b = runCatching { decoder.decode(second) }.getOrNull() ?: return false
    if (a.size != 24 * 16 || b.size != a.size) return false
    return comparablePixels(IntArray(a.size) { a[it].toInt() and 255 }, IntArray(b.size) { b[it].toInt() and 255 })
}

/** Extract the large day glyph groups and the smaller month digits from their actual ink columns. */
private fun stampGeometry(bitmap: Bitmap, cardTop: Int): StampGeometry? {
    val glyphs = mutableListOf<Rect>()
    var glyph: Rect? = null
    for (x in 26..181) {
        val black = (cardTop + 2..cardTop + 32).filter { y ->
            val value = pixel(bitmap, x, y)
            x < 181 && maxOf(Color.red(value), Color.green(value), Color.blue(value)) < 105
        }
        if (black.size >= 2) {
            val existing = glyph
            if (existing == null) glyph = Rect(x, black.first(), x + 1, black.last() + 1)
            else existing.union(x, black.first(), x + 1, black.last() + 1)
        } else {
            glyph?.takeIf { it.width() >= 2 }?.let(glyphs::add)
            glyph = null
        }
    }
    val day = glyphs.takeWhile { it.height() >= 15 }
    val short = glyphs.drop(day.size)
    if (day.size !in 1..2 || short.size !in 2..3 || short.any { it.height() !in 7..14 } || day.first().left !in 34..63 ||
        short.last().width() !in 14..32 || short.first().left - day.last().right !in 0..22) return null
    val marker = Line("", day.first().left, day.minOf { it.top }, short.last().right, short.maxOf { it.bottom })
    return StampGeometry(day, short.dropLast(1), marker)
}

/** Feed isolated numeric glyphs to the on-device OCR in a single batch. No date is inferred from a dropped digit. */
private suspend fun recognizeTimelineStamps(bitmap: Bitmap, cards: List<TimelineCard>): List<TimelineDate> {
    val stamps = cards.mapNotNull { it.stamp }
    if (stamps.isEmpty()) return emptyList()
    val cellHeight = 104
    val cells = stamps.flatMap { listOf(it.day, it.month) }
    val sheet = Bitmap.createBitmap(260, cells.size * cellHeight, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(sheet).apply { drawColor(Color.WHITE) }
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    cells.forEachIndexed { index, glyphs ->
        val src = Rect(
            (glyphs.first().left - 2) * bitmap.width / 999,
            (glyphs.minOf { it.top } - 2) * bitmap.height / 999,
            (glyphs.last().right + 2) * bitmap.width / 999,
            (glyphs.maxOf { it.bottom } + 2) * bitmap.height / 999,
        )
        val height = 64
        val width = (height * src.width() / src.height()).coerceIn(34, 200)
        val top = index * cellHeight + 18
        canvas.drawBitmap(bitmap, src, Rect(32, top, 32 + width, top + height), paint)
    }
    val lines = recognize(sheet, 4_000)
    val numbers = lines.mapNotNull { line ->
        if (line.bounds.size != 4) return@mapNotNull null
        val y = (line.bounds[1] + line.bounds[3]) * cells.size * cellHeight / 1998
        val index = (y / cellHeight).takeIf { it in cells.indices } ?: return@mapNotNull null
        val digits = compact(line.text)
        if (digits.length != cells[index].size || !timelineDay.matches(digits)) return@mapNotNull null
        index to (digits.toIntOrNull() ?: return@mapNotNull null)
    }.groupBy({ it.first }, { it.second })
    return stamps.mapIndexedNotNull { index, stamp ->
        val day = numbers[index * 2]?.distinct()?.singleOrNull()?.takeIf { it in 1..31 } ?: return@mapIndexedNotNull null
        val month = numbers[index * 2 + 1]?.distinct()?.singleOrNull()?.takeIf { it in 1..12 } ?: return@mapIndexedNotNull null
        TimelineDate(stamp.marker, day, month)
    }
}

private enum class TimelineOwner { Cover, Toolbar }

private fun timelineOwner(lines: List<Line>, target: String): TimelineOwner? = when {
    lines.any { it.text == target && it.x >= 560 && it.y in 135..535 } -> TimelineOwner.Cover
    lines.any { it.text == target && it.x in 300..700 && it.y in 25..95 } -> TimelineOwner.Toolbar
    else -> null
}

private fun dateLabel(line: Line): TimelineDate? {
    fun valid(day: String, month: String): TimelineDate? {
        val dayNumber = day.toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        val monthNumber = month.toIntOrNull()?.takeIf { it in 1..12 && !month.startsWith('0') } ?: return null
        return TimelineDate(line, dayNumber, monthNumber)
    }
    val separated = groupedTimelineDate.matchEntire(line.text)?.groupValues
    if (separated != null) return valid(separated[1], separated[2])
    val digits = joinedTimelineDate.matchEntire(compact(line.text))?.groupValues?.get(1) ?: return null
    return (1..2).mapNotNull { split ->
        val month = digits.drop(split)
        if (month.length !in 1..2) null else valid(digits.take(split), month)
    }.singleOrNull()
}

private fun timelineDates(frame: Frame): List<TimelineDate> {
    val sidebar = frame.lines.filter { it.left < 180 && it.right <= 192 && it.y in 108..932 }
    val candidates = sidebar.mapNotNull { marker ->
        dateLabel(marker) ?: run {
            val day = compact(marker.text).takeIf(timelineDay::matches)?.toIntOrNull() ?: return@mapNotNull null
            val month = sidebar.firstNotNullOfOrNull { neighbor ->
                if (neighbor.left !in (marker.left + 10)..(marker.left + 140) || abs(neighbor.y - marker.y) > 17) null
                else timelineMonth.matchEntire(compact(neighbor.text))?.groupValues?.get(1)?.toIntOrNull()
            } ?: return@mapNotNull null
            TimelineDate(marker, day, month)
        }
    }.filter { it.day in 1..31 && it.month in 1..12 }.sortedBy { it.marker.y }
    val fallback = candidates.fold(mutableListOf<TimelineDate>()) { rows, row ->
        if (rows.none { it.day == row.day && it.month == row.month && abs(it.marker.y - row.marker.y) < 18 }) rows.add(row)
        rows
    }.filter { candidate -> candidates.none { other ->
        abs(candidate.marker.y - other.marker.y) < 12 && (candidate.day != other.day || candidate.month != other.month)
    } }.filter { candidate ->
        val nearby = frame.timelineCards.mapNotNull { it.stamp }.minByOrNull { abs(it.marker.y - candidate.marker.y) }
            ?.takeIf { abs(it.marker.y - candidate.marker.y) < 23 }
        val monthDigits = if (candidate.month >= 10) 2 else 1
        (nearby == null || nearby.month.size == monthDigits) &&
            frame.segmentedDates.none { abs(it.marker.y - candidate.marker.y) < 23 }
    }
    return (frame.segmentedDates + fallback).sortedBy { it.marker.y }
}

private fun timelineTitle(parts: List<Line>, card: TimelineCard?): String? {
    val readable = parts.filter { usableTitle(it.text) && videoTimelineSource.matchEntire(it.text) == null &&
        it.text.count(Char::isLetterOrDigit) >= 4 && (card == null || (it.right - it.left >= 95 && it.right >= 398)) }
    val title = readable.firstOrNull { it.text.count { ch -> ch in '\u3400'..'\u9fff' } >= 3 }
        ?: readable.firstOrNull()
    return title?.text ?: if (card == null) parts.firstOrNull { usableTitle(it.text) }?.text
        else parts.firstOrNull { videoTimelineSource.matches(it.text) }?.text
}

private fun sameCard(first: TimelineCard?, second: TimelineCard?): Boolean {
    if (first == null || second == null || abs((first.bottom - first.top) - (second.bottom - second.top)) > 4) return false
    return comparablePixels(first.fingerprint, second.fingerprint)
}

private fun comparablePixels(a: IntArray, b: IntArray): Boolean {
    if (a.count { it < 210 } < 18 || b.count { it < 210 } < 18) return false
    var distance = 0
    var distant = 0
    for (index in a.indices) {
        val difference = abs(a[index] - b[index])
        distance += difference
        if (difference > 35) distant++
    }
    return distance <= a.size * 10 && distant <= a.size / 10
}

private fun parseTimeline(frame: Frame, target: String): TimelinePage? {
    val owner = timelineOwner(frame.lines, target) ?: return null
    if (frame.hasDetailHeader()) return null
    val dates = timelineDates(frame)
    val headers = frame.lines.filter { it.left < 220 && it.y in 90..925 }.mapNotNull {
        timelineYear.matchEntire(compact(it.text))?.groupValues?.get(1)?.toIntOrNull()?.let { year -> it.y to year }
    }.sortedBy { it.first }
    val rows = dates.mapIndexedNotNull { index, row ->
        val marker = row.marker
        val card = frame.timelineCards.singleOrNull { marker.y in it.top + 3..it.top + 37 }
        val bottom = minOf(dates.getOrNull(index + 1)?.marker?.top ?: 940,
            headers.firstOrNull { it.first > marker.y }?.first ?: 940, card?.bottom?.plus(1) ?: 940)
        val top = card?.top ?: marker.top - 7
        val parts = frame.lines.filter { it.left >= 180 && it.y in top until bottom }.sortedBy { it.y }
        val title = timelineTitle(parts, card) ?: return@mapIndexedNotNull null
        val year = headers.lastOrNull { it.first < marker.y - 4 }?.second
        TimelineRow(row.day, row.month, year, card?.top ?: marker.y,
            WemikaMomentPost(null, title.take(500), momentKind(parts, title),
                complete = titleComplete(title) && !videoTimelineSource.matches(title),
                mediaSource = mediaSource(parts, videoTimelineSource), visualKey = frame.rowKeys[marker.y]), card)
    }
    val end = frame.lines.any { it.x in 240..760 && it.y in 300..925 &&
        it.y > (rows.lastOrNull()?.y ?: 0) && endOfTimeline.matches(compact(it.text)) }
    return TimelinePage(rows, owner == TimelineOwner.Cover, end)
}

private fun sameTitle(first: String, second: String): Boolean {
    val a = compact(first).replace(trailingEllipsis, "")
    val b = compact(second).replace(trailingEllipsis, "")
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true
    return (a.length >= 8 && !titleComplete(first) && b.startsWith(a)) ||
        (b.length >= 8 && !titleComplete(second) && a.startsWith(b))
}

private data class TimelineAnchor(val previous: Int, val next: Int, val shift: Int)
private data class TimelineOverlap(val anchors: List<TimelineAnchor>, val firstNew: Int)

private fun timelineOverlap(previous: List<TimelineRow>, next: List<TimelineRow>): TimelineOverlap? {
    val candidates = previous.flatMapIndexed { oldIndex, old ->
        next.mapIndexedNotNull { newIndex, new ->
            val shift = old.y - new.y
            if (shift !in 15..720 || old.day != new.day || old.month != new.month ||
                (old.post.date != null && new.explicitYear != null && old.post.date.take(4).toInt() != new.explicitYear)) null
            else TimelineAnchor(oldIndex, newIndex, shift)
        }
    }
    val clusters = candidates.map { anchor -> candidates.filter { abs(it.shift - anchor.shift) <= 23 } }
        .distinct()
        .filter { cluster -> cluster.map { it.previous }.distinct().size == cluster.size &&
            cluster.map { it.next }.distinct().size == cluster.size }
    val bestSize = clusters.maxOfOrNull { it.size } ?: return null
    val anchors = clusters.singleOrNull { it.size == bestSize } ?: return null
    if (anchors.size == 1) {
        val anchor = anchors.single()
        val old = previous[anchor.previous]
        val new = next[anchor.next]
        if (anchor.previous != previous.lastIndex || anchor.next != 0 ||
            (!sameTitle(old.post.title, new.post.title) && !sameCard(old.card, new.card))) return null
    } else if (anchors.map { anchor -> previous[anchor.previous].let { it.day to it.month } }.distinct().size < 2) {
        return null
    }
    // A date may be unreadable in one viewport. Only append rows below the translated previous boundary.
    val previousBottom = previous.last().y - anchors.map { it.shift }.average()
    val firstNew = next.indexOfFirst { it.y > previousBottom + 23 }.takeIf { it >= 0 } ?: next.size
    if (anchors.any { it.next >= firstNew }) return null
    return TimelineOverlap(anchors, firstNew)
}

private fun sameTimelineViewport(previous: List<TimelineRow>, next: List<TimelineRow>): Boolean =
    previous.size == next.size && previous.zip(next).all { (old, new) ->
        old.day == new.day && old.month == new.month && abs(old.y - new.y) < 15 &&
            (sameTitle(old.post.title, new.post.title) || sameCard(old.card, new.card))
    }

private fun dateRows(rows: List<TimelineRow>, lastDate: LocalDate?, coverYear: Int?, today: LocalDate): List<TimelineRow> {
    var latest = lastDate ?: today
    var year = lastDate?.year ?: coverYear
    return rows.map { row ->
        val candidateYear = row.explicitYear ?: year
        val date = candidateYear?.let { runCatching { LocalDate.of(it, row.month, row.day) }.getOrNull() }
            ?.takeUnless { it > latest || it > today }
        latest = date ?: latest
        year = date?.year
        row.copy(post = row.post.copy(date = date?.toString()))
    }
}

private suspend fun readTimeline(
    app: MikaApp, service: ScreenAccessibility, initial: Frame, target: String, firstPage: TimelinePage,
): WemikaMomentsCapture {
    val today = LocalDate.now()
    val coveredTop = firstPage.hasCover
    var frame = initial
    var page: TimelinePage = firstPage
    var recent = dateRows(page.rows, null, today.year.takeIf { coveredTop }, today)
    val captured = recent.toMutableList()
    var pages = 1
    var stationary = false
    var stopReason = "page_limit"
    while (!page.hasEnd && pages < MAX_TIMELINE_PAGES) {
        val current = frame
        val nextFrame = try {
            withTimeoutOrNull(15_000) {
                if (!scrollTimeline(app, service, current)) return@withTimeoutOrNull null
                delay(575)
                readMoments(app, service, target, readingTimeline = true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            null
        }
        if (nextFrame == null) {
            stopReason = "frame_unavailable"
            break
        }
        if (nextFrame.windowId != current.windowId || nextFrame.width != current.width || nextFrame.height != current.height) {
            stopReason = "window_changed"
            break
        }
        val next = parseTimeline(nextFrame, target)
        Log.i(TAG, "stage=page page=${pages + 1} tree=${nextFrame.treeLines} ocr=${nextFrame.ocrLines} " +
            "sidebar=${nextFrame.sidebarLines} owner=${next != null} dates=${timelineDates(nextFrame).size} " +
            "segmented=${nextFrame.segmentedDates.size} rows=${next?.rows?.size ?: 0}")
        if (next == null) {
            stopReason = "page_unverified"
            break
        }
        if (sameTimelineViewport(recent, next.rows)) {
            if (next.hasEnd) page = next
            if (stationary || next.hasEnd) {
                stopReason = "stationary"
                break
            }
            stationary = true
            frame = nextFrame
            continue
        }
        stationary = false
        val overlap = timelineOverlap(recent, next.rows)
        if (overlap == null) {
            stopReason = "overlap_unverified"
            break
        }
        val previousDate = recent.asReversed().firstNotNullOfOrNull { it.post.date }?.let(LocalDate::parse)
        val newlyObserved = dateRows(next.rows.drop(overlap.firstNew), previousDate, null, today)
        captured.addAll(newlyObserved)
        pages++
        frame = nextFrame
        page = next
        recent = overlap.anchors.sortedBy { it.next }.map { anchor ->
            next.rows[anchor.next].copy(post = recent[anchor.previous].post)
        } + newlyObserved
    }
    val coverage = if (coveredTop && page.hasEnd && captured.all { it.post.date != null }) WemikaMomentsCoverage.VisibleEnd
        else WemikaMomentsCoverage.Partial
    Log.i(TAG, "stage=stop reason=${if (page.hasEnd) "visible_end" else stopReason} pages=$pages rows=${captured.size}")
    return WemikaMomentsCapture(captured.map { it.post }, pages, coverage)
}

private suspend fun scrollTimeline(app: MikaApp, service: ScreenAccessibility, frame: Frame): Boolean {
    if (!currentFrame(app, service, frame)) return false
    val path = Path().apply {
        moveTo(frame.width * .52f, frame.height * .80f)
        lineTo(frame.width * .52f, frame.height * .50f)
    }
    return service.gesture(MAIN, path, 650)
}

private fun findLikeMenu(frame: Frame, detail: Detail): LikeMenu? {
    // The open popup can cover the timestamp. Retain the previously verified action row and post identity.
    val author = frame.hasAuthor(detail.target)
    val composer = frame.hasDetailComposer()
    val detailAnchor = frame.hasDetailHeader() || frame.dots.any { abs(it.second - detail.dateLine.y) <= 18 }
    val caption = sameDetailCaption(frame.detailCaptionPixels, detail.captionPixels) ||
        frame.lines.any { it.y < detail.dateLine.y - 12 && sameTitle(it.text, detail.post.title) }
    val popup = frame.menuBands.firstOrNull { abs((it.first + it.last) / 2 - detail.dateLine.y) <= 35 }
    val visualState = popup?.let { frame.menuHearts[it] }
    val row = frame.lines.filter { abs(it.y - detail.dateLine.y) <= 34 && (popup == null || it.y in popup) }
    Log.i(TAG, "stage=action_menu author=$author composer=$composer anchor=$detailAnchor caption=$caption " +
        "popup=${popup != null} likeLabels=${row.count { menuControlText(it.text) in (likeLabels + likedLabels) }} " +
        "comments=${row.count { menuControlText(it.text) in commentLabels }} heart=$visualState")
    if (frame.windowId != detail.windowId || !author || !composer || !detailAnchor || !caption) return null
    val comments = row.filter { menuControlText(it.text) in commentLabels && it.x in 555..890 }
    val actions = row.filter { candidate ->
        menuControlText(candidate.text) in (likeLabels + likedLabels) && candidate.x in 395..667 &&
            comments.any { it.x - candidate.x in 95..360 && abs(it.y - candidate.y) <= 19 }
    }
    val states = actions.map { menuControlText(it.text) in likedLabels }.distinct()
    if (states.size == 1) {
        val state = states.single()
        if (visualState != null && visualState != state) return null
        return LikeMenu(actions.first(), state)
    }
    if (actions.isNotEmpty() || popup == null) return null

    // Local OCR can place both controls in the same line. Use the popup's left half only after both exact labels match.
    val combined = row.firstNotNullOfOrNull { candidate ->
        if (candidate.left !in 390..560 || candidate.right !in 715..865) return@firstNotNullOfOrNull null
        val words = menuControlText(candidate.text)
        (likeLabels + likedLabels).firstNotNullOfOrNull { label ->
            if (!words.startsWith(label) || menuControlText(words.removePrefix(label)) !in commentLabels) null
            else LikeMenu(Line(label, 455, popup.first, 605, popup.last), label in likedLabels)
        }
    }
    if (combined != null && (visualState == null || combined.liked == visualState)) return combined
    if (combined != null || visualState == null || comments.isEmpty()) return null
    return LikeMenu(Line("", 468, popup.first, 604, popup.last), visualState)
}

private suspend fun openLikeMenu(app: MikaApp, service: ScreenAccessibility, frame: Frame, detail: Detail): Frame? {
    val verified = parseDetail(frame, detail.target)?.takeIf { sameDetail(it, detail) } ?: return null
    val buttons = frame.controls.filter { it.x >= 865 && abs(it.y - verified.dateLine.y) <= 19 &&
        it.right - it.left in 8..150 && it.bottom - it.top in 8..85 && it.text in menuLabels }.distinctBy { it.x to it.y }
    val position = buttons.singleOrNull()?.let { it.x to it.y } ?: frame.dots
        .filter { abs(it.second - verified.dateLine.y) <= 18 }.minByOrNull { abs(it.second - verified.dateLine.y) } ?: return null
    if (!tap(app, service, frame, position.first, position.second)) return null
    delay(325)
    return readMoments(app, service, detail.target)
}

private suspend fun tap(app: MikaApp, service: ScreenAccessibility, frame: Frame, x: Int, y: Int): Boolean =
    currentFrame(app, service, frame) &&
        service.taps(MAIN, x * (frame.width - 1) / 999f, y * (frame.height - 1) / 999f, 1, 65, 0)

private fun currentFrame(app: MikaApp, service: ScreenAccessibility, frame: Frame): Boolean =
    currentWindow(app, service, frame.windowId, frame.generation)

private fun currentWindow(app: MikaApp, service: ScreenAccessibility, windowId: Int, generation: Long): Boolean =
    wechatWindows(app, service)?.firstOrNull()?.id == windowId && ScreenAccessibility.windowGeneration() == generation
