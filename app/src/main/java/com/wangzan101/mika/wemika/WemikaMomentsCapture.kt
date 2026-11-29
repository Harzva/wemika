package com.wangzan101.mika.wemika

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.PhoneOcr
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.ScreenReader
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.MikaPause
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class WemikaMomentPost(val date: String?, val title: String, val kind: String, val liked: Boolean? = null)

private const val MAIN = Display.DEFAULT_DISPLAY
private val captureLock = Mutex()
private val detailDate = Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日(\\d{1,2}):(\\d{2})")
private val timelineDate = Regex("(\\d{2})(\\d{1,2})月")
private val timelineDay = Regex("\\d{1,2}")
private val timelineMonth = Regex("(\\d{1,2})月")
private val timelineYear = Regex("(\\d{4})年")
private val spaces = Regex("\\s+")
private val detailLabels = setOf("详情", "詳情", "Details")
private val commentLabels = setOf("评论", "評論", "Comment")
private val likeLabels = setOf("赞", "讚", "Like")
private val likedLabels = setOf("取消", "取消赞", "取消讚", "Unlike")
private val menuLabels = setOf("", "更多", "操作", "评论", "評論", "More", "··", "••", "…")

/** Only operates on the selected WeChat view and archives text evidence from the visible screen. */
internal suspend fun captureWemikaMoments(app: MikaApp, contact: String, requestLike: Boolean): List<WemikaMomentPost> =
    captureLock.withLock {
        val target = clean(contact)
        require(target.isNotEmpty()) { "请先填写微信联系人名称" }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) { "朋友圈读取需要 Android 11 或更新版本" }
        val service = checkNotNull(ScreenAccessibility.instance.value) { "请先在系统设置中开启 WeMika 无障碍服务" }
        val initial = withTimeoutOrNull(25_000) {
            while (wechatWindows(app, service) == null) delay(160)
            readMoments(app, service)
        } ?: error("请从最近任务切回已选中的微信朋友圈")

        val detail = parseDetail(initial, target)
        if (detail == null) {
            check(!requestLike) { "请先打开该联系人的一条朋友圈详情，再确认点赞" }
            val posts = parseTimeline(initial, target)
            check(posts.isNotEmpty()) { "请打开该联系人的朋友圈详情或个人朋友圈顶部，核对可见姓名后重试" }
            return@withLock posts
        }

        var frame = initial
        var menu = findLikeMenu(frame, detail)
        if (menu == null) {
            frame = openLikeMenu(app, service, frame, detail) ?: run {
                check(!requestLike) { "未能确认这条朋友圈的点赞菜单" }
                return@withLock listOf(detail.post)
            }
            menu = findLikeMenu(frame, detail)
        }
        if (!requestLike) return@withLock listOf(detail.post.copy(liked = menu?.liked))
        val action = checkNotNull(menu) { "未能确认这条朋友圈的点赞状态" }
        if (action.liked) return@withLock listOf(detail.post.copy(liked = true))
        check(tap(app, service, frame, action.label.x, action.label.y)) { "未能在已验证的菜单中点击赞" }

        // Never retry the mutation. Reopening the menu is only to verify the resulting state.
        delay(420)
        frame = readMoments(app, service)
        menu = findLikeMenu(frame, detail)
        if (menu == null) {
            val after = parseDetail(frame, target)
            val verified = after?.takeIf { it.identity == detail.identity && frame.windowId == initial.windowId }
            if (verified != null) menu = openLikeMenu(app, service, frame, verified)?.let { findLikeMenu(it, verified) }
        }
        check(menu?.liked == true) { "已点击赞，但微信界面未能验证点赞结果，请在详情中核对" }
        listOf(detail.post.copy(liked = true))
    }

private data class Line(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2
}

private data class Frame(
    val lines: List<Line>, val controls: List<Line>, val dots: List<Pair<Int, Int>>, val width: Int, val height: Int,
    val windowId: Int, val generation: Long,
)

private data class Detail(
    val target: String, val stamp: LocalDateTime, val dateLine: Line, val post: WemikaMomentPost, val windowId: Int,
) {
    val identity get() = Triple(target, stamp, post.title)
}

private data class LikeMenu(val label: Line, val liked: Boolean)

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

private suspend fun readMoments(app: MikaApp, service: ScreenAccessibility): Frame {
    repeat(4) { attempt ->
        try {
            return readMomentFrame(app, service)
        } catch (e: MomentsPageChanging) {
            if (attempt == 3) throw e
            delay(400)
        }
    }
    throw MomentsPageChanging()
}

private suspend fun readMomentFrame(app: MikaApp, service: ScreenAccessibility): Frame {
    val windows = wechatWindows(app, service) ?: throw MomentsPageChanging()
    val windowId = windows.first().id
    val generation = ScreenAccessibility.windowGeneration()
    val shot = service.takeMainScreenshot() as? ScreenAccessibility.MainShot.Ok ?: error("无法读取微信屏幕")
    val bitmap = shot.bitmap
    val width = bitmap.width
    val height = bitmap.height
    val dots: List<Pair<Int, Int>>
    val recognized = try {
        val visibleSamples = (1..9).sumOf { row -> (1..9).count { column ->
            val rgb = bitmap.getPixel(width * column / 10, height * row / 10)
            ((rgb shr 16) and 255) + ((rgb shr 8) and 255) + (rgb and 255) >= 36
        } }
        check(visibleSamples >= 8) { "微信当前页面不可截图" }
        if (wechatWindows(app, service)?.firstOrNull()?.id != windowId ||
            ScreenAccessibility.windowGeneration() != generation) throw MomentsPageChanging()
        dots = visibleMenuDots(bitmap)
        try {
            withTimeoutOrNull(4_500) { PhoneOcr.read(bitmap.copy(Bitmap.Config.ARGB_8888, false)) }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    } finally {
        bitmap.recycle()
    }
    val current = wechatWindows(app, service) ?: throw MomentsPageChanging()
    if (current.firstOrNull()?.id != windowId || ScreenAccessibility.windowGeneration() != generation) throw MomentsPageChanging()
    val entries = ScreenReader.read(current, width, height).entries
    val text = entries.filterNot { it.element.secret }.mapNotNull { line(it.element.name, it.element.bounds) }
    val ocr = recognized.mapNotNull { line(it.text, it.bounds) }
    val controls = entries.filter { it.element.clickable && !it.element.secret }
        .mapNotNull { line(it.element.name, it.element.bounds, allowEmpty = true) }
    return Frame((text + ocr).distinctBy { Triple(it.text, it.x / 12, it.y / 12) }, controls, dots, width, height, windowId, generation)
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
private fun menuControlText(text: String): String = compact(text).trimStart('口', '□', '○', '♡', '♥', '❤')

private fun Frame.hasDetailHeader() = lines.any { it.text in detailLabels && it.x in 250..750 && it.y in 20..105 }
private fun Frame.hasAuthor(target: String) = lines.any { it.text == target && it.left < 560 && it.y in 90..410 }

private fun parseDetail(frame: Frame, target: String): Detail? {
    if (!frame.hasDetailHeader() || !frame.hasAuthor(target)) return null
    if (frame.lines.none { it.y >= 760 && (it.text.startsWith("发表评论") || it.text.startsWith("發表評論") || it.text.startsWith("Comment")) }) return null
    val author = frame.lines.filter { it.text == target && it.left < 560 && it.y in 90..410 }.minByOrNull { it.y } ?: return null
    val dated = frame.lines.mapNotNull { line ->
        val values = detailDate.matchEntire(compact(line.text))?.groupValues?.drop(1)?.map(String::toInt)
        if (values == null || line.x > 670 || line.y <= author.y + 20) null else
            runCatching { LocalDateTime.of(values[0], values[1], values[2], values[3], values[4]) }.getOrNull()?.let { line to it }
    }.distinctBy { it.second }.singleOrNull() ?: return null
    val parts = frame.lines.filter { it.y > author.y + 13 && it.y < dated.first.y - 8 && it.left >= 90 }
        .sortedBy { it.y }
    val link = parts.any { it.text.contains("mp.weixin.qq.com", true) || it.text.startsWith("公众号") || it.text.startsWith("公眾號") }
    val caption = parts.firstOrNull { usableTitle(it.text) }?.text ?: return null
    val kind = if (link) "link" else if (caption == "图片" || caption == "圖片") "photo" else if (caption == "视频" || caption == "影片") "video" else "text"
    return Detail(target, dated.second, dated.first, WemikaMomentPost(dated.second.toLocalDate().toString(), caption.take(500), kind), frame.windowId)
}

private fun usableTitle(text: String) = text.isNotBlank() && text !in (commentLabels + likeLabels + likedLabels) &&
    !text.startsWith("公众号") && !text.startsWith("公眾號") && !text.contains("mp.weixin.qq.com", true)

private fun parseTimeline(frame: Frame, target: String): List<WemikaMomentPost> {
    if (frame.lines.none { it.text == target && it.x >= 500 && it.y in 100..530 }) return emptyList()
    data class DatedRow(val marker: Line, val day: Int, val month: Int)
    val sidebar = frame.lines.filter { it.left < 180 }
    val candidates = sidebar.mapNotNull { marker ->
        val combined = timelineDate.matchEntire(compact(marker.text))?.groupValues
        if (combined != null) DatedRow(marker, combined[1].toInt(), combined[2].toInt()) else {
            val day = compact(marker.text).takeIf(timelineDay::matches)?.toIntOrNull() ?: return@mapNotNull null
            val month = sidebar.firstNotNullOfOrNull { neighbor ->
                if (neighbor.left <= marker.left || abs(neighbor.y - marker.y) > 15) null
                else timelineMonth.matchEntire(compact(neighbor.text))?.groupValues?.get(1)?.toIntOrNull()
            } ?: return@mapNotNull null
            DatedRow(marker, day, month)
        }
    }.filter { it.day in 1..31 && it.month in 1..12 }.sortedBy { it.marker.y }
    val dates = candidates.fold(mutableListOf<DatedRow>()) { rows, row ->
        if (rows.none { it.day == row.day && it.month == row.month && abs(it.marker.y - row.marker.y) < 18 }) rows.add(row)
        rows
    }
    return dates.mapIndexedNotNull { index, row ->
        val marker = row.marker
        val bottom = dates.getOrNull(index + 1)?.marker?.top ?: 925
        val parts = frame.lines.filter { it.left >= 180 && it.y in (marker.top - 4) until bottom }.sortedBy { it.y }
        val title = parts.firstOrNull { usableTitle(it.text) }?.text ?: return@mapIndexedNotNull null
        val year = frame.lines.filter { it.left < 220 && it.y < marker.y }.sortedByDescending { it.y }.firstNotNullOfOrNull {
            timelineYear.matchEntire(compact(it.text))?.groupValues?.get(1)?.toIntOrNull()
        }
        // The current-year layout can omit the year. Preserve explicit uncertainty instead of guessing.
        val date = year?.let { runCatching { LocalDate.of(it, row.month, row.day).toString() }.getOrNull() }
        val kind = if (parts.any { it.text.contains("mp.weixin.qq.com", true) }) "link" else if (parts.any { it.text.endsWith("的视频") || it.text.endsWith("的影片") }) "video" else "text"
        WemikaMomentPost(date, title.take(500), kind)
    }.distinct()
}

private fun findLikeMenu(frame: Frame, detail: Detail): LikeMenu? {
    if (frame.windowId != detail.windowId || !frame.hasDetailHeader() || !frame.hasAuthor(detail.target) ||
        frame.lines.none { it.text == detail.post.title }) return null
    val row = frame.lines.filter { abs(it.y - detail.dateLine.y) <= 30 }
    val comment = row.firstOrNull { menuControlText(it.text) in commentLabels && it.x in 570..880 } ?: return null
    val actions = row.filter { menuControlText(it.text) in (likeLabels + likedLabels) && it.x in 350 until comment.x }
    val states = actions.map { menuControlText(it.text) in likedLabels }.distinct()
    if (states.size != 1) return null
    return LikeMenu(actions.first(), states.single())
}

private suspend fun openLikeMenu(app: MikaApp, service: ScreenAccessibility, frame: Frame, detail: Detail): Frame? {
    val verified = parseDetail(frame, detail.target)?.takeIf { it.identity == detail.identity } ?: return null
    val buttons = frame.controls.filter { it.x >= 865 && abs(it.y - verified.dateLine.y) <= 19 &&
        it.right - it.left in 8..150 && it.bottom - it.top in 8..85 && it.text in menuLabels }.distinctBy { it.x to it.y }
    val position = buttons.singleOrNull()?.let { it.x to it.y } ?: frame.dots
        .filter { abs(it.second - verified.dateLine.y) <= 18 }.minByOrNull { abs(it.second - verified.dateLine.y) } ?: return null
    if (!tap(app, service, frame, position.first, position.second)) return null
    delay(325)
    return readMoments(app, service)
}

private suspend fun tap(app: MikaApp, service: ScreenAccessibility, frame: Frame, x: Int, y: Int): Boolean =
    wechatWindows(app, service)?.firstOrNull()?.id == frame.windowId && ScreenAccessibility.windowGeneration() == frame.generation &&
        service.taps(MAIN, x * (frame.width - 1) / 999f, y * (frame.height - 1) / 999f, 1, 65, 0)
