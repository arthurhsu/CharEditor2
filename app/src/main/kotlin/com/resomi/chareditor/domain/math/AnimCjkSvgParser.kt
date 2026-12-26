package com.resomi.chareditor.domain.math

/**
 * Pure-Kotlin parser for AnimCJK SVG stroke-order files (`svgsZhHant/{dec}.svg` / `svgsZhHans/{dec}.svg`).
 * Extracts ordered stroke median polylines (`clip-path="url(...)"`) in AnimCJK's `1024x1024` coordinate space.
 */
object AnimCjkSvgParser {
    private val PATH_TAG_REGEX = Regex("""<path\b[^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val CLIP_PATH_ATTR_REGEX = Regex("""(?:^|\s)clip-path\s*=""", RegexOption.IGNORE_CASE)
    private val D_ATTR_REGEX = Regex("""(?:^|\s)d\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val TOKEN_REGEX = Regex("""[MmLlHhVvCcQqSsTtAaZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")
    private const val CURVE_SUBDIVISIONS = 4

    /**
     * Returns ordered median polylines (one per stroke, start -> end) in `0..1024` SVG coordinates,
     * or an empty list if no valid median paths are present.
     */
    fun parseMedians(svgText: String): List<List<PointD>> {
        if (svgText.isBlank()) return emptyList()
        val medians = mutableListOf<List<PointD>>()
        for (tagMatch in PATH_TAG_REGEX.findAll(svgText)) {
            val tag = tagMatch.value
            if (!CLIP_PATH_ATTR_REGEX.containsMatchIn(tag)) continue
            val dMatch = D_ATTR_REGEX.find(tag) ?: continue
            val dValue = dMatch.groupValues[1].ifEmpty { dMatch.groupValues[2] }
            val pts = parsePathData(dValue)
            if (pts.size >= 2) {
                medians.add(pts)
            }
        }
        return medians
    }

    internal fun parsePathData(d: String): List<PointD> {
        if (d.isBlank()) return emptyList()
        val tokens = TOKEN_REGEX.findAll(d).map { it.value }.toList()
        if (tokens.isEmpty()) return emptyList()

        val points = mutableListOf<PointD>()
        var idx = 0
        var cmd = '\u0000'
        var curX = 0.0
        var curY = 0.0
        var startX = 0.0
        var startY = 0.0
        var lastCtrlX = 0.0
        var lastCtrlY = 0.0
        var prevCmd = '\u0000'

        fun isCommand(tok: String): Boolean = tok.length == 1 && tok[0].isLetter()

        fun nextDouble(): Double? {
            if (idx >= tokens.size || isCommand(tokens[idx])) return null
            val v = tokens[idx].toDoubleOrNull() ?: return null
            if (!v.isFinite()) return null
            idx++
            return v
        }

        fun appendPt(
            x: Double,
            y: Double,
        ) {
            if (!x.isFinite() || !y.isFinite()) return
            val last = points.lastOrNull()
            if (last == null || last.x != x || last.y != y) {
                points.add(PointD(x, y))
            }
        }

        while (idx < tokens.size) {
            val iterStartIdx = idx
            if (isCommand(tokens[idx])) {
                cmd = tokens[idx][0]
                idx++
            } else if (cmd == '\u0000') {
                break
            }

            when (cmd) {
                'M', 'm' -> {
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    if (cmd == 'm' && points.isNotEmpty()) {
                        curX += x
                        curY += y
                    } else {
                        curX = x
                        curY = y
                    }
                    startX = curX
                    startY = curY
                    appendPt(curX, curY)
                    // Subsequent coordinate pairs after M/m are implicit L/l per SVG spec.
                    cmd = if (cmd == 'M') 'L' else 'l'
                    prevCmd = 'M'
                }
                'L', 'l' -> {
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    if (cmd == 'l') {
                        curX += x
                        curY += y
                    } else {
                        curX = x
                        curY = y
                    }
                    appendPt(curX, curY)
                    prevCmd = cmd
                }
                'H', 'h' -> {
                    val x = nextDouble() ?: break
                    curX = if (cmd == 'h') curX + x else x
                    appendPt(curX, curY)
                    prevCmd = cmd
                }
                'V', 'v' -> {
                    val y = nextDouble() ?: break
                    curY = if (cmd == 'v') curY + y else y
                    appendPt(curX, curY)
                    prevCmd = cmd
                }
                'Q', 'q' -> {
                    val x1 = nextDouble() ?: break
                    val y1 = nextDouble() ?: break
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    val cx = if (cmd == 'q') curX + x1 else x1
                    val cy = if (cmd == 'q') curY + y1 else y1
                    val nx = if (cmd == 'q') curX + x else x
                    val ny = if (cmd == 'q') curY + y else y
                    sampleQuadratic(curX, curY, cx, cy, nx, ny, ::appendPt)
                    lastCtrlX = cx
                    lastCtrlY = cy
                    curX = nx
                    curY = ny
                    prevCmd = cmd
                }
                'T', 't' -> {
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    val cx = if (prevCmd == 'Q' || prevCmd == 'q' || prevCmd == 'T' || prevCmd == 't') 2 * curX - lastCtrlX else curX
                    val cy = if (prevCmd == 'Q' || prevCmd == 'q' || prevCmd == 'T' || prevCmd == 't') 2 * curY - lastCtrlY else curY
                    val nx = if (cmd == 't') curX + x else x
                    val ny = if (cmd == 't') curY + y else y
                    sampleQuadratic(curX, curY, cx, cy, nx, ny, ::appendPt)
                    lastCtrlX = cx
                    lastCtrlY = cy
                    curX = nx
                    curY = ny
                    prevCmd = cmd
                }
                'C', 'c' -> {
                    val x1 = nextDouble() ?: break
                    val y1 = nextDouble() ?: break
                    val x2 = nextDouble() ?: break
                    val y2 = nextDouble() ?: break
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    val c1x = if (cmd == 'c') curX + x1 else x1
                    val c1y = if (cmd == 'c') curY + y1 else y1
                    val c2x = if (cmd == 'c') curX + x2 else x2
                    val c2y = if (cmd == 'c') curY + y2 else y2
                    val nx = if (cmd == 'c') curX + x else x
                    val ny = if (cmd == 'c') curY + y else y
                    sampleCubic(curX, curY, c1x, c1y, c2x, c2y, nx, ny, ::appendPt)
                    lastCtrlX = c2x
                    lastCtrlY = c2y
                    curX = nx
                    curY = ny
                    prevCmd = cmd
                }
                'S', 's' -> {
                    val x2 = nextDouble() ?: break
                    val y2 = nextDouble() ?: break
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    val c1x = if (prevCmd == 'C' || prevCmd == 'c' || prevCmd == 'S' || prevCmd == 's') 2 * curX - lastCtrlX else curX
                    val c1y = if (prevCmd == 'C' || prevCmd == 'c' || prevCmd == 'S' || prevCmd == 's') 2 * curY - lastCtrlY else curY
                    val c2x = if (cmd == 's') curX + x2 else x2
                    val c2y = if (cmd == 's') curY + y2 else y2
                    val nx = if (cmd == 's') curX + x else x
                    val ny = if (cmd == 's') curY + y else y
                    sampleCubic(curX, curY, c1x, c1y, c2x, c2y, nx, ny, ::appendPt)
                    lastCtrlX = c2x
                    lastCtrlY = c2y
                    curX = nx
                    curY = ny
                    prevCmd = cmd
                }
                'A', 'a' -> {
                    // Consume all 7 SVG arc parameters (rx, ry, rotation, largeArc, sweep, x, y).
                    nextDouble() ?: break
                    nextDouble() ?: break
                    nextDouble() ?: break
                    nextDouble() ?: break
                    nextDouble() ?: break
                    val x = nextDouble() ?: break
                    val y = nextDouble() ?: break
                    curX = if (cmd == 'a') curX + x else x
                    curY = if (cmd == 'a') curY + y else y
                    appendPt(curX, curY)
                    prevCmd = cmd
                }
                'Z', 'z' -> {
                    curX = startX
                    curY = startY
                    appendPt(curX, curY)
                    prevCmd = cmd
                    cmd = '\u0000'
                }
                else -> break
            }
            if (idx == iterStartIdx) break
        }
        return points
    }

    private fun sampleQuadratic(
        x0: Double,
        y0: Double,
        cx: Double,
        cy: Double,
        x1: Double,
        y1: Double,
        emit: (Double, Double) -> Unit,
    ) {
        for (step in 1..CURVE_SUBDIVISIONS) {
            val t = step.toDouble() / CURVE_SUBDIVISIONS
            val u = 1.0 - t
            emit(
                u * u * x0 + 2 * u * t * cx + t * t * x1,
                u * u * y0 + 2 * u * t * cy + t * t * y1,
            )
        }
    }

    private fun sampleCubic(
        x0: Double,
        y0: Double,
        c1x: Double,
        c1y: Double,
        c2x: Double,
        c2y: Double,
        x1: Double,
        y1: Double,
        emit: (Double, Double) -> Unit,
    ) {
        for (step in 1..CURVE_SUBDIVISIONS) {
            val t = step.toDouble() / CURVE_SUBDIVISIONS
            val u = 1.0 - t
            val uu = u * u
            val tt = t * t
            emit(
                uu * u * x0 + 3 * uu * t * c1x + 3 * u * tt * c2x + tt * t * x1,
                uu * u * y0 + 3 * uu * t * c1y + 3 * u * tt * c2y + tt * t * y1,
            )
        }
    }
}
