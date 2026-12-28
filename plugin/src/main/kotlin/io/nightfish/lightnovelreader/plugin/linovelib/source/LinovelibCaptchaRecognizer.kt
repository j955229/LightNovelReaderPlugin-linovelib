package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlin.math.abs
import kotlin.math.roundToInt

internal object LinovelibCaptchaRecognizer {
    const val MAX_WIDTH = 256
    const val MAX_HEIGHT = 128

    private const val FOREGROUND_DIFF_THRESHOLD = 15
    private const val MIN_CANDIDATE_WIDTH = 3
    private const val MAX_CANDIDATE_WIDTH = 10
    private const val MIN_CANDIDATE_HEIGHT = 6
    private const val MAX_CANDIDATE_HEIGHT = 12
    private const val MIN_CANDIDATE_PIXELS = 8
    private const val MIN_MATCH_SCORE = 0.9
    private const val EXTRA_PIXEL_PENALTY = 0.02
    private const val EXPECTED_CHAR_COUNT = 4
    private const val MAX_STRICT_EXTRA_PIXELS = 1

    internal class GlyphTemplate(
        val char: Char,
        val width: Int,
        val height: Int,
        val xs: IntArray,
        val ys: IntArray
    ) {
        val pixelCount: Int get() = xs.size
    }

    internal val templates: List<GlyphTemplate> = listOf(
        template('a', "..#####./.##...##/......##/.#######/##....##/##...###/.####.##"),
        template('b', "##....../##....../##....../##.###../###..##./##....##/##....##/##....##/###..##./##.###.."),
        template('c', "..#####./.##...##/##....../##....../##....../.##...##/..#####."),
        template('d', "......##/......##/......##/..###.##/.##..###/##....##/##....##/##....##/.##..###/..###.##"),
        template('e', "..####../.##..##./##....##/########/##....../.##...##/..#####."),
        template('f', "...####./..##..##/..##..##/..##..../..##..../######../..##..../..##..../..##..../..##...."),
        template('g', ".#####.#/##...###/##...##./##...##./.#####../##....../.######./##....##/.######."),
        template('h', "##....../##....../##....../##.###../###..##./##....##/##....##/##....##/##....##/##....##"),
        template('i', "..##../..##../....../.###../..##../..##../..##../..##../..##../######"),
        template('j', ".....##/.....##/......./....###/.....##/.....##/.....##/.....##/.....##/##...##/##...##/.#####."),
        template('k', "##...../##...../##...../##..##./##.##../####.../####.../##.##../##..##./##...##"),
        template('l', "###./.##./.##./.##./.##./.##./.##./.##./.##./####"),
        template('m', "#.##.##./##.##.##/##.##.##/##.##.##/##.##.##/##.##.##/##.##.##"),
        template('n', "##.###../###..##./##....##/##....##/##....##/##....##/##....##"),
        template('o', "..####../.##..##./##....##/##....##/##....##/.##..##./..####.."),
        template('p', "##.###../###..##./##....##/##....##/##....##/###..##./##.###../##....../##......"),
        template('q', "..###.##/.##..###/##....##/##....##/##....##/.##..###/..###.##/......##/......##"),
        template('r', "##.####./.###..##/.##...../.##...../.##...../.##...../.##....."),
        template('s', ".######./##....##/##....../.######./......##/##....##/.######."),
        template('t', "..##..../..##..../######../..##..../..##..../..##..../..##..../..##..##/...####."),
        template('u', "##....##/##....##/##....##/##....##/##....##/.##..###/..###.##"),
        template('v', "##....##/##....##/.##..##./.##..##./..####../..####../...##..."),
        template('w', "##....##/##....##/##.##.##/##.##.##/##.##.##/########/.##..##."),
        template('x', "##....##/.##..##./..####../...##.../..####../.##..##./##....##"),
        template('y', "##....##/##....##/##....##/##....##/##....##/.##..###/..###.##/#.....##/.######."),
        template('z', "######/....##/...##./..##../.##.../##..../######"),
        template('0', "...##.../..####../.##..##./##....##/##....##/##....##/##....##/.##..##./..####../...##..."),
        template('1', "..##../.###../####../..##../..##../..##../..##../..##../..##../######"),
        template('2', "..####../.##..##./##....##/......##/.....##./....##../...##.../..##..../.##...../########"),
        template('3', ".#####../##...##./......##/.....##./...###../.....##./......##/......##/##...##./.#####.."),
        template('4', ".....##./....###./...####./..##.##./.##..##./##...##./########/.....##./.....##./.....##."),
        template('5', "#######./##....../##....../##.###../###..##./......##/......##/##....##/.##..##./..####.."),
        template('6', "..####../.##..##./##....#./##....../##.###../###..##./##....##/##....##/.##..##./..####.."),
        template('7', "########/......##/......##/.....##./....##../...##.../..##..../.##...../##....../##......"),
        template('8', "..####../.##..##./##....##/.##..##./..####../.##..##./##....##/##....##/.##..##./..####.."),
        template('9', "..####../.##..##./##....##/##....##/.##..###/..###.##/......##/.#....##/.##..##./..####..")
    )

    fun recognize(width: Int, height: Int, argb: IntArray): String? {
        if (width !in 1..MAX_WIDTH || height !in 1..MAX_HEIGHT) return null
        if (argb.size < width * height) return null

        val background = fitBackground(width, height, argb) ?: return null
        val groups = groupForeground(width, height, argb, background)
        val matched = matchCandidates(groups)
        val filtered = filterShadows(matched)

        if (filtered.size != EXPECTED_CHAR_COUNT) return null
        if (filtered.any { it.hits != it.targetPixels || it.extra > MAX_STRICT_EXTRA_PIXELS }) return null

        return filtered
            .sortedWith(compareBy<MatchedCandidate>({ it.minX }, { it.minY }))
            .joinToString(separator = "") { it.char.toString() }
    }

    private fun fitBackground(width: Int, height: Int, argb: IntArray): BackgroundGradient? {
        val reliableThreshold = maxOf(12, height / 2 + 1)
        val reliableX = IntArray(width)
        val reliableR = IntArray(width)
        val reliableG = IntArray(width)
        val reliableB = IntArray(width)
        var reliableCount = 0
        val counts = HashMap<Int, Int>(height)

        for (x in 0 until width) {
            counts.clear()
            var modeColor = 0
            var modeCount = 0
            for (y in 0 until height) {
                val rgb = argb[y * width + x] and 0x00FFFFFF
                val count = (counts[rgb] ?: 0) + 1
                counts[rgb] = count
                if (count > modeCount) {
                    modeCount = count
                    modeColor = rgb
                }
            }
            if (modeCount >= reliableThreshold) {
                reliableX[reliableCount] = x
                reliableR[reliableCount] = (modeColor ushr 16) and 0xFF
                reliableG[reliableCount] = (modeColor ushr 8) and 0xFF
                reliableB[reliableCount] = modeColor and 0xFF
                reliableCount++
            }
        }

        if (reliableCount < 2) return null

        var sumX = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        for (i in 0 until reliableCount) {
            sumX += reliableX[i]
            sumR += reliableR[i]
            sumG += reliableG[i]
            sumB += reliableB[i]
        }
        val meanX = sumX / reliableCount
        val meanR = sumR / reliableCount
        val meanG = sumG / reliableCount
        val meanB = sumB / reliableCount

        var denom = 0.0
        var covR = 0.0
        var covG = 0.0
        var covB = 0.0
        for (i in 0 until reliableCount) {
            val dx = reliableX[i] - meanX
            denom += dx * dx
            covR += dx * (reliableR[i] - meanR)
            covG += dx * (reliableG[i] - meanG)
            covB += dx * (reliableB[i] - meanB)
        }
        if (denom == 0.0) return null

        val slopeR = covR / denom
        val slopeG = covG / denom
        val slopeB = covB / denom
        val interceptR = meanR - slopeR * meanX
        val interceptG = meanG - slopeG * meanX
        val interceptB = meanB - slopeB * meanX

        val bgR = IntArray(width) { x -> (slopeR * x + interceptR).roundToInt().coerceIn(0, 255) }
        val bgG = IntArray(width) { x -> (slopeG * x + interceptG).roundToInt().coerceIn(0, 255) }
        val bgB = IntArray(width) { x -> (slopeB * x + interceptB).roundToInt().coerceIn(0, 255) }
        return BackgroundGradient(bgR, bgG, bgB)
    }

    private fun groupForeground(
        width: Int,
        height: Int,
        argb: IntArray,
        background: BackgroundGradient
    ): Map<Int, MutableList<Int>> {
        val groups = HashMap<Int, MutableList<Int>>()
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val rgb = argb[rowOffset + x] and 0x00FFFFFF
                val r = (rgb ushr 16) and 0xFF
                val g = (rgb ushr 8) and 0xFF
                val b = rgb and 0xFF
                val diff = abs(r - background.r[x]) + abs(g - background.g[x]) + abs(b - background.b[x])
                if (diff > FOREGROUND_DIFF_THRESHOLD) {
                    groups.getOrPut(rgb) { ArrayList() }.add(packPoint(x, y))
                }
            }
        }
        return groups
    }

    private fun matchCandidates(groups: Map<Int, List<Int>>): List<MatchedCandidate> {
        val matched = ArrayList<MatchedCandidate>()
        for (points in groups.values) {
            if (points.size < MIN_CANDIDATE_PIXELS) continue

            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE
            for (point in points) {
                val x = pointX(point)
                val y = pointY(point)
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }

            val boxW = maxX - minX + 1
            val boxH = maxY - minY + 1
            if (boxW !in MIN_CANDIDATE_WIDTH..MAX_CANDIDATE_WIDTH) continue
            if (boxH !in MIN_CANDIDATE_HEIGHT..MAX_CANDIDATE_HEIGHT) continue

            val grid = BooleanArray(boxW * boxH)
            for (point in points) {
                val nx = pointX(point) - minX
                val ny = pointY(point) - minY
                grid[ny * boxW + nx] = true
            }

            var bestChar = '\u0000'
            var bestHits = 0
            var bestExtra = Int.MAX_VALUE
            var bestTargetPixels = 0
            var bestScore = Double.NEGATIVE_INFINITY

            for (template in templates) {
                val targetPixels = template.pixelCount
                for (dx in -1..1) {
                    for (dy in -1..1) {
                        var hits = 0
                        for (i in 0 until targetPixels) {
                            val nx = template.xs[i] + dx
                            val ny = template.ys[i] + dy
                            if (nx in 0 until boxW && ny in 0 until boxH && grid[ny * boxW + nx]) {
                                hits++
                            }
                        }
                        val extra = points.size - hits
                        val score = hits.toDouble() / targetPixels - EXTRA_PIXEL_PENALTY * extra
                        if (score > bestScore) {
                            bestScore = score
                            bestChar = template.char
                            bestHits = hits
                            bestExtra = extra
                            bestTargetPixels = targetPixels
                        }
                    }
                }
            }

            if (bestScore >= MIN_MATCH_SCORE) {
                matched += MatchedCandidate(
                    char = bestChar,
                    hits = bestHits,
                    extra = bestExtra,
                    targetPixels = bestTargetPixels,
                    minX = minX,
                    minY = minY,
                    pixels = HashSet(points)
                )
            }
        }
        return matched
    }

    private fun filterShadows(matched: List<MatchedCandidate>): List<MatchedCandidate> {
        if (matched.size <= 1) return matched
        val kept = ArrayList<MatchedCandidate>(matched.size)
        for (candidate in matched) {
            var isShadow = false
            for (other in matched) {
                if (other.pixels.size <= candidate.pixels.size) continue
                var overlap = 0
                for (point in candidate.pixels) {
                    val x = pointX(point)
                    val y = pointY(point)
                    if (x > 0 && y > 0 && packPoint(x - 1, y - 1) in other.pixels) {
                        overlap++
                    }
                }
                if (overlap * 4 >= candidate.pixels.size * 3) {
                    isShadow = true
                    break
                }
            }
            if (!isShadow) kept += candidate
        }
        return kept
    }

    private fun template(char: Char, pattern: String): GlyphTemplate {
        val rows = pattern.split('/')
        val height = rows.size
        val width = rows.first().length
        val xs = ArrayList<Int>()
        val ys = ArrayList<Int>()
        for (y in rows.indices) {
            val row = rows[y]
            require(row.length == width) { "Inconsistent template row width for $char" }
            for (x in row.indices) {
                when (row[x]) {
                    '#' -> {
                        xs += x
                        ys += y
                    }
                    '.' -> Unit
                    else -> error("Unexpected template symbol '${row[x]}' for $char")
                }
            }
        }
        return GlyphTemplate(char, width, height, xs.toIntArray(), ys.toIntArray())
    }

    private fun packPoint(x: Int, y: Int): Int = (y shl 16) or x
    private fun pointX(point: Int): Int = point and 0xFFFF
    private fun pointY(point: Int): Int = point ushr 16

    private class BackgroundGradient(val r: IntArray, val g: IntArray, val b: IntArray)

    private class MatchedCandidate(
        val char: Char,
        val hits: Int,
        val extra: Int,
        val targetPixels: Int,
        val minX: Int,
        val minY: Int,
        val pixels: Set<Int>
    )
}
