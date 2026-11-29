package com.wangzan101.mika.wemika

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Path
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
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal data class WemikaMomentPost(
    val date: String?, val title: String, val kind: String, val liked: Boolean? = null,
    val publishedTime: String? = null, val complete: Boolean = true,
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
private const val MAX_TIMELINE_PAGES = 8
private val captureLock = Mutex()
private val minuteOfDay = DateTimeFormatter.ofPattern("HH:mm")
private val detailDate = Regex("(\\d{4})年(\\d{1,2})月(\\d{1,2})日(\\d{1,2}):(\\d{2})")
private val timelineDate = Regex("(\\d{2})(\\d{1,2})月")
private val timelineDay = Regex("\\d{1,2}")
private val timelineMonth = Regex("(\\d{1,2})月")
private val timelineYear = Regex("(\\d{4})年")
private val website = Regex("(?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,}(?:/[^\\s]*)?")
private val endOfTimeline = Regex("(?:朋友|对方|對方)?[仅僅]展示.*(?:朋友圈|動態|动态)[。.]?|(?:没有更多|沒有更多|已显示全部|已顯示全部)(?:朋友圈|内容|內容|动态|動態)[。.]?")
private val spaces = Regex("\\s+")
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
        val initial = withTimeoutOrNull(25_000) {
            while (wechatWindows(app, service) == null) delay(160)
            readMoments(app, service)
        } ?: error("请从最近任务切回已选中的微信朋友圈")

        val detail = parseDetail(initial, target)
        if (detail == null) {
            check(!requestLike) { "请先打开该联系人的一条朋友圈详情，再确认点赞" }
            return@withLock readTimeline(app, service, initial, target)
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
        frame = readMoments(app, service)
        menu = findLikeMenu(frame, detail)
        if (menu == null) {
            val after = parseDetail(frame, target)
            val verified = after?.takeIf { it.identity == detail.identity && frame.windowId == initial.windowId }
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
    val menuBands: List<IntRange>
    val recognized = try {
        val visibleSamples = (1..9).sumOf { row -> (1..9).count { column ->
            val rgb = bitmap.getPixel(width * column / 10, height * row / 10)
            ((rgb shr 16) and 255) + ((rgb shr 8) and 255) + (rgb and 255) >= 36
        } }
        check(visibleSamples >= 8) { "微信当前页面不可截图" }
        if (wechatWindows(app, service)?.firstOrNull()?.id != windowId ||
            ScreenAccessibility.windowGeneration() != generation) throw MomentsPageChanging()
        dots = visibleMenuDots(bitmap)
        menuBands = visibleMenuBands(bitmap, dots)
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
    return Frame((text + ocr).distinctBy { Triple(it.text, it.x / 12, it.y / 12) }, controls, dots,
        width, height, windowId, generation, menuBands)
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
private fun menuControlText(text: String): String = compact(text).trimStart('口', '□', '○', '♡', '♥', '❤', '\uFE0F')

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
    val caption = parts.firstOrNull { usableTitle(it.text) }?.text ?: return null
    val post = WemikaMomentPost(
        dated.second.toLocalDate().toString(), caption.take(500), momentKind(parts, caption),
        publishedTime = dated.second.format(minuteOfDay), complete = titleComplete(caption),
    )
    return Detail(target, dated.second, dated.first, post, frame.windowId)
}

private fun usableTitle(text: String) = text.isNotBlank() && text !in (commentLabels + likeLabels + likedLabels) &&
    !text.startsWith("公众号") && !text.startsWith("公眾號") && !text.startsWith("视频号") && !text.startsWith("視頻號") &&
    !website.matches(compact(text)) && !endOfTimeline.matches(compact(text))

private fun titleComplete(text: String) = text.length <= 500 && !text.endsWith("...") && !text.endsWith("…")

private fun momentKind(parts: List<Line>, title: String): String = when {
    parts.any { website.matches(compact(it.text)) || it.text.startsWith("公众号") || it.text.startsWith("公眾號") } -> "link"
    parts.any { it.text.startsWith("视频号") || it.text.startsWith("視頻號") || it.text.endsWith("的视频") || it.text.endsWith("的影片") } -> "video"
    title == "图片" || title == "圖片" -> "photo"
    title == "视频" || title == "影片" -> "video"
    else -> "text"
}

private data class TimelineDate(val marker: Line, val day: Int, val month: Int)
private data class TimelineRow(val day: Int, val month: Int, val explicitYear: Int?, val y: Int, val post: WemikaMomentPost)
private data class TimelinePage(val rows: List<TimelineRow>, val hasCover: Boolean, val hasEnd: Boolean)

private fun parseTimeline(frame: Frame, target: String): TimelinePage? {
    val cover = frame.lines.any { it.text == target && it.x >= 560 && it.y in 135..535 }
    val toolbar = frame.lines.any { it.text == target && it.x in 300..700 && it.y in 25..95 }
    if ((!cover && !toolbar) || frame.hasDetailHeader()) return null

    val sidebar = frame.lines.filter { it.left < 180 && it.y in 115..918 }
    val candidates = sidebar.mapNotNull { marker ->
        val combined = timelineDate.matchEntire(compact(marker.text))?.groupValues
        if (combined != null) TimelineDate(marker, combined[1].toInt(), combined[2].toInt()) else {
            val day = compact(marker.text).takeIf(timelineDay::matches)?.toIntOrNull() ?: return@mapNotNull null
            val month = sidebar.firstNotNullOfOrNull { neighbor ->
                if (neighbor.left !in (marker.left + 10)..(marker.left + 140) || abs(neighbor.y - marker.y) > 17) null
                else timelineMonth.matchEntire(compact(neighbor.text))?.groupValues?.get(1)?.toIntOrNull()
            } ?: return@mapNotNull null
            TimelineDate(marker, day, month)
        }
    }.filter { it.day in 1..31 && it.month in 1..12 }.sortedBy { it.marker.y }
    val dates = candidates.fold(mutableListOf<TimelineDate>()) { rows, row ->
        if (rows.none { it.day == row.day && it.month == row.month && abs(it.marker.y - row.marker.y) < 18 }) rows.add(row)
        rows
    }
    val headers = frame.lines.filter { it.left < 220 && it.y in 90..925 }.mapNotNull {
        timelineYear.matchEntire(compact(it.text))?.groupValues?.get(1)?.toIntOrNull()?.let { year -> it.y to year }
    }.sortedBy { it.first }
    val rows = dates.mapIndexedNotNull { index, row ->
        val marker = row.marker
        val bottom = minOf(dates.getOrNull(index + 1)?.marker?.top ?: 940,
            headers.firstOrNull { it.first > marker.y }?.first ?: 940)
        val parts = frame.lines.filter { it.left >= 180 && it.y in (marker.top - 7) until bottom }.sortedBy { it.y }
        val title = parts.firstOrNull { usableTitle(it.text) }?.text ?: return@mapIndexedNotNull null
        val year = headers.lastOrNull { it.first < marker.y - 4 }?.second
        TimelineRow(row.day, row.month, year, marker.y, WemikaMomentPost(null, title.take(500), momentKind(parts, title),
            complete = titleComplete(title)))
    }
    val end = frame.lines.any { it.x in 240..760 && it.y in 300..925 &&
        it.y > (rows.lastOrNull()?.y ?: 0) && endOfTimeline.matches(compact(it.text)) }
    return TimelinePage(rows, cover, end)
}

private fun sameTitle(first: String, second: String): Boolean {
    val a = compact(first).trimEnd('.', '…')
    val b = compact(second).trimEnd('.', '…')
    if (a.isEmpty() || b.isEmpty()) return false
    if (a == b) return true
    return (a.length >= 8 && !titleComplete(first) && b.startsWith(a)) ||
        (b.length >= 8 && !titleComplete(second) && a.startsWith(b))
}

private fun timelineOverlap(previous: List<TimelineRow>, next: List<TimelineRow>): Int? {
    val options = (1..minOf(previous.size, next.size)).filter { count ->
        val pairs = previous.takeLast(count).zip(next.take(count))
        if (!pairs.all { (old, new) -> old.day == new.day && old.month == new.month && sameTitle(old.post.title, new.post.title) &&
                (old.post.date == null || new.explicitYear == null || old.post.date.take(4).toInt() == new.explicitYear) }) return@filter false
        val shifts = pairs.map { (old, new) -> old.y - new.y }
        shifts.all { it in 15..720 && abs(it - shifts.first()) <= 75 }
    }
    return options.singleOrNull()
}

private fun sameTimelineViewport(previous: List<TimelineRow>, next: List<TimelineRow>): Boolean =
    previous.size == next.size && previous.zip(next).all { (old, new) ->
        old.day == new.day && old.month == new.month && abs(old.y - new.y) < 15 && sameTitle(old.post.title, new.post.title)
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

private suspend fun readTimeline(app: MikaApp, service: ScreenAccessibility, initial: Frame, target: String): WemikaMomentsCapture {
    val firstPage = parseTimeline(initial, target)
    check(firstPage != null && firstPage.rows.isNotEmpty()) { "请打开该联系人的个人朋友圈顶部，核对可见姓名后重试" }
    val today = LocalDate.now()
    val coveredTop = firstPage.hasCover
    var frame = initial
    var page: TimelinePage = firstPage
    var recent = dateRows(page.rows, null, today.year.takeIf { coveredTop }, today)
    val captured = recent.toMutableList()
    var pages = 1
    var stationary = false
    while (!page.hasEnd && pages < MAX_TIMELINE_PAGES) {
        val current = frame
        val nextFrame = try {
            withTimeoutOrNull(8_000) {
                if (!scrollTimeline(app, service, current)) return@withTimeoutOrNull null
                delay(575)
                readMoments(app, service)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            null
        } ?: break
        if (nextFrame.windowId != current.windowId || nextFrame.width != current.width || nextFrame.height != current.height) break
        val next = parseTimeline(nextFrame, target) ?: break
        if (sameTimelineViewport(recent, next.rows)) {
            if (next.hasEnd) page = next
            if (stationary || next.hasEnd) break
            stationary = true
            frame = nextFrame
            continue
        }
        stationary = false
        val overlap = timelineOverlap(recent, next.rows) ?: break
        val newestMatch = recent[recent.size - overlap]
        val previousDate = newestMatch.post.date?.let(LocalDate::parse)
        val dated = dateRows(next.rows, previousDate, null, today)
        val newlyObserved = dated.drop(overlap)
        captured.addAll(newlyObserved)
        pages++
        frame = nextFrame
        page = next
        recent = recent.takeLast(overlap).zip(dated.take(overlap)).map { (old, new) -> new.copy(post = old.post) } + newlyObserved
    }
    val coverage = if (coveredTop && page.hasEnd && captured.all { it.post.date != null }) WemikaMomentsCoverage.VisibleEnd
        else WemikaMomentsCoverage.Partial
    return WemikaMomentsCapture(captured.map { it.post }, pages, coverage)
}

private suspend fun scrollTimeline(app: MikaApp, service: ScreenAccessibility, frame: Frame): Boolean {
    if (!currentFrame(app, service, frame)) return false
    val path = Path().apply {
        moveTo(frame.width * .52f, frame.height * .86f)
        lineTo(frame.width * .52f, frame.height * .48f)
    }
    return service.gesture(MAIN, path, 510)
}

private fun findLikeMenu(frame: Frame, detail: Detail): LikeMenu? {
    if (frame.windowId != detail.windowId || !frame.hasDetailHeader() || !frame.hasAuthor(detail.target) ||
        frame.lines.none { it.y < detail.dateLine.y - 12 && sameTitle(it.text, detail.post.title) }) return null
    val popup = frame.menuBands.firstOrNull { abs((it.first + it.last) / 2 - detail.dateLine.y) <= 35 }
    val row = frame.lines.filter { abs(it.y - detail.dateLine.y) <= 34 && (popup == null || it.y in popup) }
    val comments = row.filter { menuControlText(it.text) in commentLabels && it.x in 555..890 }
    val actions = row.filter { candidate ->
        menuControlText(candidate.text) in (likeLabels + likedLabels) && candidate.x in 395..667 &&
            comments.any { it.x - candidate.x in 95..360 && abs(it.y - candidate.y) <= 19 }
    }
    val states = actions.map { menuControlText(it.text) in likedLabels }.distinct()
    if (states.size == 1) return LikeMenu(actions.first(), states.single())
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
    return combined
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
    currentFrame(app, service, frame) &&
        service.taps(MAIN, x * (frame.width - 1) / 999f, y * (frame.height - 1) / 999f, 1, 65, 0)

private fun currentFrame(app: MikaApp, service: ScreenAccessibility, frame: Frame): Boolean =
    wechatWindows(app, service)?.firstOrNull()?.id == frame.windowId && ScreenAccessibility.windowGeneration() == frame.generation
