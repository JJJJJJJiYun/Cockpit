package io.github.hypercar.carui

private val displayHeader = Regex("""Display: mDisplayId=(\d+)\b""")
private const val MAP_WINDOW = """Window\{([0-9a-fA-F]+) u(\d+) com\.autonavi\.minimap/com\.autonavi\.map\.activity\.UcarMapActivity\}"""
private const val PHONE_OR_UCAR_MAP_WINDOW = """Window\{([0-9a-fA-F]+) u(\d+) com\.autonavi\.minimap/com\.autonavi\.map\.activity\.(?:UcarMapActivity|NewMapActivity)\}"""
private val mapFocus = Regex("""\bmCurrentFocus=$MAP_WINDOW""")
private val anyMapFocus = Regex("""\bmCurrentFocus=$PHONE_OR_UCAR_MAP_WINDOW""")
private val amapFocus = Regex("""\bmCurrentFocus=Window\{\S+ u\d+ com\.autonavi\.minimap(?:/|\s|\})""")
private val windowHeader = Regex("""^\s*Window #\d+ Window\{""")
private val mapWindowHeader = Regex("""^\s*Window #\d+ $MAP_WINDOW:""")
private val anyMapWindowHeader = Regex("""^\s*Window #\d+ $PHONE_OR_UCAR_MAP_WINDOW:""")
private val amapWindowHeader = Regex("""^\s*Window #\d+ Window\{\S+ u\d+ com\.autonavi\.minimap(?:/|\s|\})""")
private val windowDisplay = Regex("""^\s*mDisplayId=(\d+)\b""")
private val imeVisibility = Regex("""\btype=ime\b.*?\bvisible=(true|false)\b""")

internal data class InstrumentMapWindow(val token: String, val userId: Int)

/** Xiaomi can join the end of one display and the next display header on one line. */
internal fun forDisplayLines(lines: Sequence<String>, displayId: Int, visit: (String) -> Unit): Boolean {
    var display: Int? = null
    for (line in lines) {
        if ("DUMP TIMEOUT" in line) return false
        val header = displayHeader.find(line)
        if (display == displayId) visit(if (header == null) line else line.substring(0, header.range.first))
        if (header != null) {
            display = header.groupValues[1].toIntOrNull()
            if (display == displayId) visit(line.substring(header.range.last + 1))
        }
    }
    return true
}

internal fun instrumentMapWindow(lines: Sequence<String>, displayId: Int,
    allowPhoneMapActivity: Boolean = false,
    verifyFocusedWindow: ((InstrumentMapWindow) -> InstrumentMapWindow?)? = null,
    visibleMap: (() -> InstrumentMapWindow?)? = null): InstrumentMapWindow? {
    val focusPattern = if (allowPhoneMapActivity) anyMapFocus else mapFocus
    var map: InstrumentMapWindow? = null
    var blockedAmapFocus = false
    var hidden = false
    var visible = false
    val complete = forDisplayLines(lines, displayId) { line ->
        if (line.contains("mCurrentFocus=")) {
            val matched = focusPattern.find(line)?.let { match ->
                match.groupValues[2].toIntOrNull()?.let { InstrumentMapWindow(match.groupValues[1], it) }
            }
            map = matched
            // Another AMap activity/dialog owns focus on this display: never fall back to a background map window,
            // because UID-filtered captureLayers would include the focused non-map AMap UI.
            blockedAmapFocus = matched == null && amapFocus.containsMatchIn(line)
        }
        if (line.trim() == "mImeWindow=null") hidden = true
        when (imeVisibility.find(line)?.groupValues?.get(1)) {
            "true" -> visible = true
            "false" -> hidden = true
        }
    }
    if (!complete || !hidden || visible || blockedAmapFocus) return null
    val focused = map
    if (focused != null) return if (verifyFocusedWindow != null) verifyFocusedWindow(focused) else focused
    return visibleMap?.invoke()
}

/**
 * Checks whether any other visible non-map AMap window (popup, overlay, search dialog) exists on [displayId].
 * Because captureLayers filters by UID, such windows would leak even when the map activity holds focus.
 */
internal fun hasOtherVisibleAmapWindow(
    lines: List<String>,
    displayId: Int,
    allowPhoneMapActivity: Boolean = false,
): Boolean {
    if (displayId <= 0 || lines.any { "DUMP TIMEOUT" in it }) return true
    val headerPattern = if (allowPhoneMapActivity) anyMapWindowHeader else mapWindowHeader
    val headers = lines.indices.filter { windowHeader.containsMatchIn(lines[it]) }
    for (index in headers.indices) {
        val start = headers[index]
        val headerLine = lines[start]
        if (headerPattern.find(headerLine) != null) continue
        val fields = lines.subList(start + 1, headers.getOrElse(index + 1) { lines.size })
        val isAmap = amapWindowHeader.containsMatchIn(headerLine) ||
            fields.any { "package=com.autonavi.minimap" in it }
        if (!isAmap) continue
        val onDisplay = fields.any { windowDisplay.find(it)?.groupValues?.get(1)?.toIntOrNull() == displayId }
        if (!onDisplay) continue
        val visible = fields.any { it.trim() == "isVisible=true" } && fields.any { it.trim() == "isOnScreen=true" }
        val hasSurface = fields.any { "mHasSurface=true" in it }
        if (visible && hasSurface) return true
    }
    return false
}

/** A CarWith / Car+ map can keep drawing on its virtual display while the launcher owns input focus. */
internal fun visibleInstrumentMapWindow(
    lines: List<String>,
    displayId: Int,
    allowPhoneMapActivity: Boolean = false,
): InstrumentMapWindow? =
    visibleInstrumentMapWindows(lines, setOf(displayId), allowPhoneMapActivity).singleOrNull()?.second

/** Count windows across all candidate displays before resolving ambiguity, rejecting displays with non-map AMap overlays. */
internal fun visibleInstrumentMapWindows(
    lines: List<String>,
    displayIds: Set<Int>,
    allowPhoneMapActivity: Boolean = false,
): List<Pair<Int, InstrumentMapWindow>> {
    if (lines.any { "DUMP TIMEOUT" in it }) return emptyList()
    val headerPattern = if (allowPhoneMapActivity) anyMapWindowHeader else mapWindowHeader
    val headers = lines.indices.filter { windowHeader.containsMatchIn(lines[it]) }
    val blockedDisplays = mutableSetOf<Int>()
    val matched = mutableListOf<Pair<Int, InstrumentMapWindow>>()
    for (index in headers.indices) {
        val start = headers[index]
        val headerLine = lines[start]
        val fields = lines.subList(start + 1, headers.getOrElse(index + 1) { lines.size })
        val isAmap = amapWindowHeader.containsMatchIn(headerLine) ||
            fields.any { "package=com.autonavi.minimap" in it }
        if (!isAmap) continue
        val displayId = fields.firstNotNullOfOrNull { windowDisplay.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: continue
        if (displayId <= 0 || displayId !in displayIds) continue
        val surfaceReady = fields.any { it.trim().substringBefore(" mWindowRemovalAllowed=") == "mHasSurface=true isReadyForDisplay()=true" }
        val visible = fields.any { it.trim() == "isVisible=true" } && fields.any { it.trim() == "isOnScreen=true" }
        val match = headerPattern.find(headerLine)
        if (match == null) {
            if (visible && (surfaceReady || fields.any { "mHasSurface=true" in it })) blockedDisplays += displayId
            continue
        }
        if (!surfaceReady || !visible || fields.any { "mObscured=true" in it }) continue
        val userId = match.groupValues[2].toIntOrNull() ?: continue
        matched += displayId to InstrumentMapWindow(match.groupValues[1], userId)
    }
    // Preserve multi-display ambiguity: a popup on one active display must never turn a second cached display into a unique match.
    if (matched.size > 1) return matched
    return matched.filterNot { it.first in blockedDisplays }
}

/** The reader must use the requested UID as a compositor layer filter. */
internal fun <T, R> readInstrumentMap(
    uid: Int, userId: Int, window: () -> InstrumentMapWindow?, captureUid: (Int) -> T?,
    publish: (T) -> R?, release: (T) -> Unit,
): R? {
    val before = window() ?: return null
    if (uid < 0 || before.userId != userId) return null
    val frame = captureUid(uid) ?: return null
    return try { if (window() == before) publish(frame) else null } finally { release(frame) }
}
